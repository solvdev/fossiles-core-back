package com.fossiles.fossilescorebackend.application.service.costing;

import com.fossiles.fossilescorebackend.application.dto.response.ProductCostingDtos.*;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.service.costing.ProductCostEngine.Computed;
import com.fossiles.fossilescorebackend.application.service.costing.ProductCostEngine.CurrentRates;
import com.fossiles.fossilescorebackend.application.service.costing.ProductCostEngine.LaborConfig;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.*;

/**
 * Costeo de productos: precio del cuero (promedio de proveedores; cinchos aparte), mano de obra, costo de materiales en lote,
 * costo por producto y versiones con fecha que usa el costo de lo vendido.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductCostingService {

    private static final BigDecimal MAX_PERCENT = new BigDecimal("500");

    private final NamedParameterJdbcTemplate jdbc;
    private final ProductCostEngine engine;
    private final ProductCostingAccessGuard guard;

    // ------------------------------------------------------------------ ajustes

    @Transactional(readOnly = true)
    public Settings getSettings() throws BusinessException {
        guard.assertCanView();
        return settings(engine.currentRates());
    }

    /** Precios promedio vigentes del cuero (general y de cinchos): ficha de receta y Control de Cuero. */
    @Transactional(readOnly = true)
    public Map<String, Object> leatherPrice() {
        try {
            return leatherPrice(null);
        } catch (ResourceNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Sin {@code materialId}, la respuesta de siempre. Con él, además el promedio que usaría el costeo
     * de ese cuero: el móvil si ya tiene, y si no el de la lista de su tipo.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> leatherPrice(Long materialId) throws ResourceNotFoundException {
        CurrentRates rates = engine.currentRates();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pricePerSqft", rates.rates().leatherPrice());
        out.put("isDefault", rates.leatherDefault());
        out.put("suppliers", rates.leatherPrices().stream().filter(p -> p.active() && !p.cincho()).count());
        out.put("cinchoPricePerSqft", rates.rates().cinchoLeatherPrice());
        out.put("cinchoIsDefault", rates.cinchoLeatherDefault());
        out.put("cinchoSuppliers", rates.leatherPrices().stream().filter(p -> p.active() && p.cincho()).count());
        if (materialId == null) {
            return out;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT m.name, li.avg_cost
                FROM material m
                LEFT JOIN leather_inventory li ON li.material_id = m.id
                WHERE m.id = :id
                """, new MapSqlParameterSource("id", materialId));
        if (rows.isEmpty()) {
            throw new ResourceNotFoundException("No existe el material de cuero " + materialId + ".");
        }
        Map<String, Object> row = rows.get(0);
        boolean cincho = ProductCostMath.isCinchoLeatherName(row.get("name") == null ? null : row.get("name").toString());
        BigDecimal moving = toBig(row.get("avg_cost"));
        BigDecimal list = cincho ? rates.rates().cinchoLeatherPrice() : rates.rates().leatherPrice();
        boolean useMoving = moving != null && moving.signum() > 0;
        out.put("materialId", materialId);
        out.put("avgCost", useMoving ? moving : list);
        out.put("costSource", useMoving ? ProductCostMath.SOURCE_MOVING_AVG : ProductCostMath.SOURCE_LIST_FALLBACK);
        return out;
    }

    private static BigDecimal toBig(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        return new BigDecimal(value.toString());
    }

    @Transactional
    public Settings saveLeatherPrices(LeatherPricesRequest request) throws BusinessException {
        guard.assertCanEdit();
        List<LeatherPriceInput> prices = request == null || request.prices() == null ? List.of() : request.prices();
        List<LeatherPriceInput> clean = new ArrayList<>();
        for (LeatherPriceInput p : prices) {
            if (p == null) {
                continue;
            }
            String name = p.supplierName() == null ? "" : p.supplierName().trim();
            if (p.supplierId() == null && name.isEmpty()) {
                throw new BusinessException("Cada precio de cuero necesita el proveedor.");
            }
            if (p.pricePerSqft() == null || p.pricePerSqft().signum() < 0) {
                throw new BusinessException("El precio por pie² de " + (name.isEmpty() ? "un proveedor" : name)
                        + " debe ser 0 o mayor.");
            }
            if (p.pricePerSqft().compareTo(new BigDecimal("1000")) > 0) {
                throw new BusinessException("El precio por pie² de " + name + " parece incorrecto (más de Q1,000).");
            }
            clean.add(p);
        }
        if (clean.stream().noneMatch(p -> !Boolean.TRUE.equals(p.cincho()) && !Boolean.FALSE.equals(p.active()))) {
            throw new BusinessException("Deje al menos un proveedor activo para calcular el promedio del cuero de bolsas.");
        }
        Long userId = guard.currentUserId();
        jdbc.update("DELETE FROM cost_leather_price", new MapSqlParameterSource());
        int order = 0;
        for (LeatherPriceInput p : clean) {
            String name = p.supplierName() == null ? null : p.supplierName().trim();
            if ((name == null || name.isEmpty()) && p.supplierId() != null) {
                List<String> names = jdbc.queryForList("SELECT name FROM supplier WHERE id = :id",
                        new MapSqlParameterSource("id", p.supplierId()), String.class);
                name = names.isEmpty() ? "Proveedor " + p.supplierId() : names.get(0);
            }
            jdbc.update("""
                    INSERT INTO cost_leather_price (supplier_id, supplier_name, price_per_sqft, active, sort_order,
                                                    updated_at, updated_by, leather_type)
                    VALUES (:sid, :name, :price, :active, :ord, :now, :uid, :type)
                    """, new MapSqlParameterSource()
                    .addValue("sid", p.supplierId()).addValue("name", name)
                    .addValue("price", p.pricePerSqft().setScale(4, RoundingMode.HALF_UP))
                    .addValue("active", !Boolean.FALSE.equals(p.active())).addValue("ord", order++)
                    .addValue("now", Timestamp.valueOf(GuatemalaDateTime.now())).addValue("uid", userId)
                    .addValue("type", Boolean.TRUE.equals(p.cincho())
                            ? ProductCostEngine.LEATHER_CINCHO : ProductCostEngine.LEATHER_GENERAL));
        }
        CurrentRates rates = engine.currentRates();
        if (!Boolean.FALSE.equals(request.applyToMaterials())) {
            syncMovingAverageOntoMaterials(userId);
        }
        return settings(rates);
    }

    /**
     * El costo del material sigue al promedio móvil, no al de la lista. Un cuero sin promedio no se toca:
     * el costeo de productos usa la lista solo como respaldo.
     */
    private void syncMovingAverageOntoMaterials(Long userId) {
        jdbc.update("""
                UPDATE material m
                SET unit_cost = ROUND(li.avg_cost, 4),
                    purchase_price = CASE WHEN m.purchase_quantity IS NOT NULL AND m.purchase_quantity > 0
                                          THEN ROUND(li.avg_cost * m.purchase_quantity, 2)
                                          ELSE m.purchase_price END,
                    updated_at = :now, updated_by = COALESCE(:uid, m.updated_by)
                FROM leather_inventory li
                WHERE li.material_id = m.id
                  AND li.avg_cost IS NOT NULL
                  AND (COALESCE(m.is_primary_leather, FALSE) OR UPPER(m.name) LIKE 'CUERO%')
                """, new MapSqlParameterSource("now", Timestamp.valueOf(GuatemalaDateTime.now())).addValue("uid", userId));
    }

    @Transactional
    public Settings saveLabor(LaborRequest request) throws BusinessException {
        guard.assertCanEdit();
        if (request == null) {
            throw new BusinessException("Faltan los datos de mano de obra.");
        }
        requireNonNegative(request.payrollMesas(), "La planilla de mesas");
        requireNonNegative(request.payrollCinchos(), "La planilla de cinchos");
        requireNonNegative(request.payrollWarehouse(), "La planilla de bodega");
        if (request.minutesMesas() != null && request.minutesMesas() <= 0) {
            throw new BusinessException("Los minutos disponibles de mesas deben ser mayores a 0.");
        }
        if (request.minutesCinchos() != null && request.minutesCinchos() <= 0) {
            throw new BusinessException("Los minutos disponibles de cinchos deben ser mayores a 0.");
        }
        if (request.tablesMesas() != null && request.tablesMesas() <= 0) {
            throw new BusinessException("El número de mesas debe ser mayor a 0.");
        }
        upsertConfig(ProductCostEngine.CFG_PAYROLL_MESAS, request.payrollMesas());
        upsertConfig(ProductCostEngine.CFG_PAYROLL_CINCHOS, request.payrollCinchos());
        upsertConfig(ProductCostEngine.CFG_PAYROLL_WAREHOUSE, request.payrollWarehouse());
        upsertConfig(ProductCostEngine.CFG_MINUTES_MESAS, request.minutesMesas());
        upsertConfig(ProductCostEngine.CFG_MINUTES_CINCHOS, request.minutesCinchos());
        upsertConfig(ProductCostEngine.CFG_TABLES_MESAS, request.tablesMesas());
        return settings(engine.currentRates());
    }

    private void upsertConfig(String key, Object value) {
        if (value == null) {
            return;
        }
        String v = value instanceof BigDecimal b ? b.stripTrailingZeros().toPlainString() : value.toString();
        MapSqlParameterSource p = new MapSqlParameterSource("k", key).addValue("v", v)
                .addValue("now", Timestamp.valueOf(GuatemalaDateTime.now()));
        int n = jdbc.update("UPDATE system_config SET config_value = :v, updated_at = :now WHERE config_key = :k", p);
        if (n == 0) {
            jdbc.update("""
                    INSERT INTO system_config (config_key, config_value, created_at, updated_at, description)
                    VALUES (:k, :v, :now, :now, 'Costeo de productos')
                    """, p);
        }
    }

    private Settings settings(CurrentRates rates) {
        List<LeatherPrice> prices = rates.leatherPrices().stream()
                .map(r -> new LeatherPrice(r.id(), r.supplierId(), r.supplierName(), r.price(), r.active(), r.updatedAt(),
                        r.cincho()))
                .toList();
        LaborConfig l = rates.labor();
        Labor labor = new Labor(l.payrollMesas(), l.payrollCinchos(), l.payrollWarehouse(), l.minutesMesas(),
                l.minutesCinchos(), l.tablesMesas(), l.hourlyMesas(), l.hourlyCinchos(), l.cinchosSource());
        List<VersionSummary> versions = listVersionsInternal();
        VersionSummary current = currentVersion(versions);
        return new Settings(prices, rates.rates().leatherPrice(), rates.leatherDefault(),
                rates.rates().cinchoLeatherPrice(), rates.cinchoLeatherDefault(), labor, current, versions.size());
    }

    // ------------------------------------------------------------------ productos

    @Transactional(readOnly = true)
    public ProductsResponse getProducts() throws BusinessException {
        guard.assertCanView();
        CurrentRates rates = engine.currentRates();
        List<Computed> computed = engine.computeAll(rates.rates());
        Map<Long, BigDecimal> saved = savedCosts();
        Map<Long, String> colorNames = colorNames();
        List<ProductRow> rows = new ArrayList<>(computed.size());
        for (Computed c : computed) {
            if (c.cost().flags().contains(ProductCostMath.FLAG_PACKAGING)) {
                continue; // empaques: no cuentan en el costo de lo vendido (decisión del usuario)
            }
            var p = c.product();
            var r = c.cost();
            BigDecimal pct = p.salePrice() == null || p.salePrice().signum() <= 0 ? null
                    : r.totalCost().divide(p.salePrice(), 4, RoundingMode.HALF_UP);
            List<ColorCost> colors = r.colors().stream()
                    .map(cc -> new ColorCost(cc.colorId(), colorNames.getOrDefault(cc.colorId(), "Color " + cc.colorId()),
                            cc.leatherSqft(), cc.totalCost(), cc.leatherMaterialId(), cc.leatherSku(),
                            cc.leatherAvgCost(), cc.costSource()))
                    .toList();
            rows.add(new ProductRow(p.id(), p.code(), p.name(), p.categoryCode() == null ? null : p.categoryCode().trim(),
                    p.categoryName(), p.status(), p.salePrice(),
                    p.prdTime() == null ? null : BigDecimal.valueOf(p.prdTime()).setScale(2, RoundingMode.HALF_UP),
                    r.materialCost(), r.leatherSqft(), r.leatherCost(), r.laborCost(), r.manualCost(), c.manualNote(),
                    r.totalCost(), pct, saved.get(p.id()), r.minLeatherSqft(), r.maxLeatherSqft(), r.bomItems(),
                    r.itemsWithoutCost(), r.bomId(), colors, r.flags(), r.leatherMaterialId(), r.leatherSku(),
                    r.leatherAvgCost(), r.costSource()));
        }
        return new ProductsResponse(settings(rates), rows);
    }

    @Transactional
    public BulkResult updateProducts(ProductsBulkRequest request) throws BusinessException {
        guard.assertCanEdit();
        List<ProductUpdate> updates = request == null || request.updates() == null ? List.of() : request.updates();
        if (updates.isEmpty()) {
            throw new BusinessException("No hay cambios que guardar.");
        }
        if (updates.size() > 2000) {
            throw new BusinessException("Demasiados cambios en una sola vez (máximo 2,000).");
        }
        Long userId = guard.currentUserId();
        Timestamp now = Timestamp.valueOf(GuatemalaDateTime.now());
        List<String> warnings = new ArrayList<>();
        int updated = 0;
        for (ProductUpdate u : updates) {
            if (u == null || u.productId() == null) {
                continue;
            }
            boolean touched = false;
            if (u.prdTime() != null) {
                if (u.prdTime().signum() < 0 || u.prdTime().compareTo(new BigDecimal("100")) > 0) {
                    throw new BusinessException("Las horas por pieza deben estar entre 0 y 100 (producto " + u.productId() + ").");
                }
                int n = jdbc.update("UPDATE product SET prd_time = :t WHERE id = :id",
                        new MapSqlParameterSource("t", u.prdTime().setScale(2, RoundingMode.HALF_UP)).addValue("id", u.productId()));
                if (n == 0) {
                    warnings.add("Producto " + u.productId() + " no existe.");
                    continue;
                }
                touched = true;
            }
            if (Boolean.TRUE.equals(u.clearManualCost())) {
                jdbc.update("DELETE FROM product_cost_override WHERE product_id = :id",
                        new MapSqlParameterSource("id", u.productId()));
                touched = true;
            } else if (u.manualCost() != null) {
                if (u.manualCost().signum() < 0) {
                    throw new BusinessException("El costo manual no puede ser negativo (producto " + u.productId() + ").");
                }
                jdbc.update("""
                        INSERT INTO product_cost_override (product_id, unit_cost, note, updated_at, updated_by)
                        VALUES (:id, :c, :note, :now, :uid)
                        ON CONFLICT (product_id) DO UPDATE SET unit_cost = EXCLUDED.unit_cost, note = EXCLUDED.note,
                            updated_at = EXCLUDED.updated_at, updated_by = EXCLUDED.updated_by
                        """, new MapSqlParameterSource("id", u.productId())
                        .addValue("c", u.manualCost().setScale(4, RoundingMode.HALF_UP))
                        .addValue("note", trim(u.manualNote(), 255)).addValue("now", now).addValue("uid", userId));
                touched = true;
            }
            if (touched) {
                updated++;
            }
        }
        return new BulkResult(updated, warnings);
    }

    // ------------------------------------------------------------------ materiales

    @Transactional(readOnly = true)
    public List<MaterialRow> getMaterials() throws BusinessException {
        guard.assertCanView();
        return jdbc.query("""
                WITH uses AS (
                    SELECT bi.material_id, COUNT(DISTINCT b.product_id) AS n
                    FROM bom_item bi JOIN bom b ON b.id = bi.bom_id
                    GROUP BY bi.material_id)
                SELECT m.id, m.sku, m.name, s.name AS supplier, u.name AS uom, m.unit_cost, m.purchase_price,
                       m.purchase_quantity, COALESCE(m.is_primary_leather, FALSE) OR UPPER(m.name) LIKE 'CUERO%' AS leather,
                       m.status, COALESCE(uses.n, 0) AS used, m.updated_at
                FROM material m
                LEFT JOIN supplier s ON s.id = m.supplier_id
                LEFT JOIN uom u ON u.id = COALESCE(m.manufacturing_uom_id, m.uom_id)
                LEFT JOIN uses ON uses.material_id = m.id
                ORDER BY m.name, m.sku
                """, new MapSqlParameterSource(), (rs, i) -> new MaterialRow(rs.getLong("id"), rs.getString("sku"),
                rs.getString("name"), rs.getString("supplier"), rs.getString("uom"), rs.getBigDecimal("unit_cost"),
                rs.getBigDecimal("purchase_price"), rs.getBigDecimal("purchase_quantity"), rs.getBoolean("leather"),
                rs.getString("status"), rs.getInt("used"),
                rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toLocalDateTime()));
    }

    @Transactional
    public BulkResult updateMaterialCosts(MaterialsBulkRequest request) throws BusinessException {
        guard.assertCanEdit();
        if (request == null) {
            throw new BusinessException("No hay cambios que guardar.");
        }
        Long userId = guard.currentUserId();
        Timestamp now = Timestamp.valueOf(GuatemalaDateTime.now());
        String sql = """
                UPDATE material
                SET unit_cost = :c,
                    purchase_price = CASE WHEN purchase_quantity > 0 THEN ROUND(:c * purchase_quantity, 2)
                                          ELSE purchase_price END,
                    updated_at = :now, updated_by = COALESCE(:uid, updated_by)
                WHERE id = :id
                """;
        int updated = 0;
        if (request.percent() != null) {
            List<Long> ids = request.materialIds() == null ? List.of() : request.materialIds();
            if (ids.isEmpty()) {
                throw new BusinessException("Seleccione los materiales a los que aplica el porcentaje.");
            }
            if (request.percent().abs().compareTo(MAX_PERCENT) > 0 || request.percent().compareTo(new BigDecimal("-100")) <= 0) {
                throw new BusinessException("El porcentaje debe estar entre -99 % y 500 %.");
            }
            BigDecimal factor = BigDecimal.ONE.add(request.percent().divide(BigDecimal.valueOf(100), 6, RoundingMode.HALF_UP));
            updated = jdbc.update("""
                    UPDATE material
                    SET unit_cost = ROUND(unit_cost * :f, 4),
                        purchase_price = CASE WHEN purchase_quantity > 0 THEN ROUND(unit_cost * :f * purchase_quantity, 2)
                                              ELSE ROUND(purchase_price * :f, 2) END,
                        updated_at = :now, updated_by = COALESCE(:uid, updated_by)
                    WHERE id IN (:ids) AND unit_cost IS NOT NULL
                    """, new MapSqlParameterSource("f", factor).addValue("ids", ids).addValue("now", now)
                    .addValue("uid", userId));
            return new BulkResult(updated, List.of());
        }
        List<MaterialCostUpdate> updates = request.updates() == null ? List.of() : request.updates();
        if (updates.isEmpty()) {
            throw new BusinessException("No hay cambios que guardar.");
        }
        List<MapSqlParameterSource> batch = new ArrayList<>();
        for (MaterialCostUpdate u : updates) {
            if (u == null || u.materialId() == null || u.unitCost() == null) {
                continue;
            }
            if (u.unitCost().signum() < 0) {
                throw new BusinessException("El costo de un material no puede ser negativo.");
            }
            batch.add(new MapSqlParameterSource("c", u.unitCost().setScale(4, RoundingMode.HALF_UP))
                    .addValue("id", u.materialId()).addValue("now", now).addValue("uid", userId));
        }
        for (int n : jdbc.batchUpdate(sql, batch.toArray(new MapSqlParameterSource[0]))) {
            updated += Math.max(n, 0);
        }
        return new BulkResult(updated, List.of());
    }

    // ------------------------------------------------------------------ versiones

    @Transactional(readOnly = true)
    public List<VersionSummary> listVersions() throws BusinessException {
        guard.assertCanView();
        return listVersionsInternal();
    }

    /**
     * Guarda el costo vigente de todos los productos como una versión desde {@code effectiveFrom}. Las ventas de
     * ese día en adelante (hasta la siguiente versión) usan estos costos.
     */
    @Transactional
    public VersionSummary saveVersion(VersionRequest request) throws BusinessException {
        guard.assertCanEdit();
        LocalDate from = request == null || request.effectiveFrom() == null ? GuatemalaDateTime.today() : request.effectiveFrom();
        if (from.isAfter(GuatemalaDateTime.today().plusYears(1)) || from.getYear() < 2000) {
            throw new BusinessException("La fecha de vigencia no es válida: " + from + ".");
        }
        CurrentRates rates = engine.currentRates();
        List<Computed> computed = engine.computeAll(rates.rates());
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update("""
                INSERT INTO product_cost_version (effective_from, note, leather_price, leather_price_cinchos,
                                                  hourly_cost_mesas, hourly_cost_cinchos, products_count,
                                                  created_at, created_by)
                VALUES (:from, :note, :lp, :lpc, :hm, :hc, 0, :now, :uid)
                """, new MapSqlParameterSource("from", from).addValue("note", trim(request == null ? null : request.note(), 255))
                .addValue("lp", rates.rates().leatherPrice()).addValue("lpc", rates.rates().cinchoLeatherPrice())
                .addValue("hm", rates.rates().hourlyMesas())
                .addValue("hc", rates.rates().hourlyCinchos())
                .addValue("now", Timestamp.valueOf(GuatemalaDateTime.now())).addValue("uid", guard.currentUserId()),
                kh, new String[]{"id"});
        Long versionId = Objects.requireNonNull(kh.getKey()).longValue();

        List<MapSqlParameterSource> rows = new ArrayList<>();
        int products = 0;
        for (Computed c : computed) {
            var r = c.cost();
            if (r.flags().contains(ProductCostMath.FLAG_PACKAGING)) {
                continue;
            }
            products++;
            boolean manual = r.manualCost() != null;
            rows.add(costRow(versionId, c.product().id(), null, r.materialCost(), r.leatherCost(), r.laborCost(),
                    r.totalCost(), r.leatherSqft(), r.laborHours(), manual));
            for (ProductCostMath.ColorCost cc : r.colors()) {
                rows.add(costRow(versionId, c.product().id(), cc.colorId(), r.materialCost(), cc.leatherCost(),
                        r.laborCost(), cc.totalCost(), cc.leatherSqft(), r.laborHours(), false));
            }
        }
        jdbc.batchUpdate("""
                INSERT INTO product_cost (version_id, product_id, color_id, material_cost, leather_cost, labor_cost,
                                          total_cost, leather_sqft, labor_hours, manual)
                VALUES (:v, :p, :c, :m, :l, :w, :t, :sq, :h, :manual)
                """, rows.toArray(new MapSqlParameterSource[0]));
        jdbc.update("UPDATE product_cost_version SET products_count = :n WHERE id = :id",
                new MapSqlParameterSource("n", products).addValue("id", versionId));
        return listVersionsInternal().stream().filter(v -> v.id().equals(versionId)).findFirst().orElseThrow();
    }

    @Transactional
    public void deleteVersion(Long id) throws BusinessException {
        guard.assertCanEdit();
        int n = jdbc.update("DELETE FROM product_cost_version WHERE id = :id", new MapSqlParameterSource("id", id));
        if (n == 0) {
            throw new BusinessException("La versión de costos " + id + " no existe.");
        }
    }

    private static MapSqlParameterSource costRow(Long versionId, long productId, Long colorId, BigDecimal material,
                                                 BigDecimal leather, BigDecimal labor, BigDecimal total,
                                                 BigDecimal sqft, BigDecimal hours, boolean manual) {
        return new MapSqlParameterSource("v", versionId).addValue("p", productId).addValue("c", colorId)
                .addValue("m", material).addValue("l", leather).addValue("w", labor).addValue("t", total)
                .addValue("sq", sqft).addValue("h", hours).addValue("manual", manual);
    }

    private List<VersionSummary> listVersionsInternal() {
        try {
            return jdbc.query("""
                    SELECT v.id, v.effective_from, v.note, v.leather_price, v.leather_price_cinchos,
                           v.hourly_cost_mesas, v.hourly_cost_cinchos, v.products_count, v.created_at,
                           NULLIF(TRIM(COALESCE(u.first_name, '') || ' ' || COALESCE(u.last_name, '')), '') AS full_name,
                           u.username
                    FROM product_cost_version v LEFT JOIN users u ON u.id = v.created_by
                    ORDER BY v.effective_from DESC, v.id DESC
                    """, new MapSqlParameterSource(), (rs, i) -> new VersionSummary(rs.getLong("id"),
                    rs.getDate("effective_from").toLocalDate(), rs.getString("note"), rs.getBigDecimal("leather_price"),
                    rs.getBigDecimal("leather_price_cinchos"),
                    rs.getBigDecimal("hourly_cost_mesas"), rs.getBigDecimal("hourly_cost_cinchos"),
                    rs.getInt("products_count"),
                    rs.getTimestamp("created_at") == null ? null : rs.getTimestamp("created_at").toLocalDateTime(),
                    rs.getString("full_name") != null ? rs.getString("full_name") : rs.getString("username")));
        } catch (DataAccessException e) {
            log.warn("product_cost_version no disponible: {}", e.getMessage());
            return List.of();
        }
    }

    /** La vigente hoy: la de fecha más reciente que no sea futura; si todas son futuras, ninguna. */
    private static VersionSummary currentVersion(List<VersionSummary> versionsDesc) {
        LocalDate today = GuatemalaDateTime.today();
        for (VersionSummary v : versionsDesc) {
            if (!v.effectiveFrom().isAfter(today)) {
                return v;
            }
        }
        return null;
    }

    /** Costo del producto (fila sin color) en la versión vigente hoy. */
    private Map<Long, BigDecimal> savedCosts() {
        VersionSummary current = currentVersion(listVersionsInternal());
        Map<Long, BigDecimal> out = new HashMap<>();
        if (current == null) {
            return out;
        }
        jdbc.query("SELECT product_id, total_cost FROM product_cost WHERE version_id = :v AND color_id IS NULL",
                new MapSqlParameterSource("v", current.id()), rs -> {
                    out.put(rs.getLong(1), rs.getBigDecimal(2));
                });
        return out;
    }

    private Map<Long, String> colorNames() {
        Map<Long, String> out = new HashMap<>();
        jdbc.query("SELECT id, name FROM colors", new MapSqlParameterSource(), rs -> {
            out.put(rs.getLong(1), rs.getString(2));
        });
        return out;
    }

    private static void requireNonNegative(BigDecimal v, String label) throws BusinessException {
        if (v != null && v.signum() < 0) {
            throw new BusinessException(label + " no puede ser negativa.");
        }
    }

    private static String trim(String v, int max) {
        if (v == null) {
            return null;
        }
        String t = v.trim();
        if (t.isEmpty()) {
            return null;
        }
        return t.length() > max ? t.substring(0, max) : t;
    }
}
