package com.fossiles.fossilescorebackend.application.service.costing;

import com.fossiles.fossilescorebackend.application.service.costing.ProductCostMath.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * Calcula el costo vigente de todos los productos con pocas consultas (sin N+1): productos, recetas, materiales,
 * recetas de cuero con su promedio móvil, costos manuales y tasas (promedio de lista y costo por hora).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ProductCostEngine {

    /** Precio del cuero que estaba fijo en el código; se usa mientras no se capturen los proveedores. */
    public static final BigDecimal DEFAULT_LEATHER_PRICE = new BigDecimal("7.75");
    public static final String CINCHO_CATEGORY = "FOSS";

    /** Valores de {@code cost_leather_price.leather_type}. */
    static final String LEATHER_GENERAL = "GENERAL";
    static final String LEATHER_CINCHO = "CINCHO";

    static final String CFG_PAYROLL_MESAS = "MANUFACTURING_PAYROLL_MESAS";
    static final String CFG_PAYROLL_CINCHOS = "MANUFACTURING_PAYROLL_CINCHOS";
    static final String CFG_PAYROLL_WAREHOUSE = "MANUFACTURING_PAYROLL_WAREHOUSE";
    static final String CFG_MINUTES_MESAS = "MANUFACTURING_MINUTES_MESAS";
    static final String CFG_MINUTES_CINCHOS = "MANUFACTURING_MINUTES_CINCHOS";
    static final String CFG_TABLES_MESAS = "MANUFACTURING_NUMBER_OF_TABLES_MESAS";

    private final NamedParameterJdbcTemplate jdbc;

    public record ProductMeta(long id, String code, String name, String status, BigDecimal salePrice,
                              Double prdTime, BigDecimal leatherConsumption, String categoryCode,
                              String categoryName) {
        public boolean cincho() {
            return categoryCode != null && CINCHO_CATEGORY.equalsIgnoreCase(categoryCode.trim());
        }
    }

    public record Computed(ProductMeta product, Result cost, String manualNote) {
    }

    public record LaborConfig(BigDecimal payrollMesas, BigDecimal payrollCinchos, BigDecimal payrollWarehouse,
                              Integer minutesMesas, Integer minutesCinchos, Integer tablesMesas,
                              BigDecimal hourlyMesas, BigDecimal hourlyCinchos, String cinchosSource) {
    }

    public record LeatherPriceRow(Long id, Long supplierId, String supplierName, BigDecimal price, boolean active,
                                  java.time.LocalDateTime updatedAt, boolean cincho) {
    }

    /** {@code cinchoLeatherDefault}: sin proveedores de cincho, los cinchos usan el precio general. */
    public record CurrentRates(Rates rates, List<LeatherPriceRow> leatherPrices, boolean leatherDefault,
                               boolean cinchoLeatherDefault, LaborConfig labor) {
    }

    // ------------------------------------------------------------------ tasas

    public CurrentRates currentRates() {
        List<LeatherPriceRow> prices = leatherPrices();
        BigDecimal avg = activeAverage(prices, false);
        BigDecimal cinchoAvg = activeAverage(prices, true);
        boolean def = avg == null;
        BigDecimal general = def ? DEFAULT_LEATHER_PRICE : avg;
        LaborConfig labor = laborConfig();
        Rates rates = new Rates(general, cinchoAvg == null ? general : cinchoAvg, labor.hourlyMesas(),
                labor.hourlyCinchos());
        return new CurrentRates(rates, prices, def, cinchoAvg == null, labor);
    }

    private static BigDecimal activeAverage(List<LeatherPriceRow> prices, boolean cincho) {
        return ProductCostMath.average(prices.stream().filter(p -> p.active() && p.cincho() == cincho)
                .map(LeatherPriceRow::price).toList());
    }

    public List<LeatherPriceRow> leatherPrices() {
        try {
            return jdbc.query("""
                    SELECT lp.id, lp.supplier_id, COALESCE(s.name, lp.supplier_name) AS supplier_name,
                           lp.price_per_sqft, lp.active, lp.updated_at, lp.leather_type
                    FROM cost_leather_price lp LEFT JOIN supplier s ON s.id = lp.supplier_id
                    ORDER BY lp.sort_order, lp.id
                    """, new MapSqlParameterSource(), (rs, i) -> new LeatherPriceRow(
                    rs.getLong("id"), (Long) rs.getObject("supplier_id", Long.class), rs.getString("supplier_name"),
                    rs.getBigDecimal("price_per_sqft"), rs.getBoolean("active"),
                    rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toLocalDateTime(),
                    LEATHER_CINCHO.equalsIgnoreCase(rs.getString("leather_type"))));
        } catch (DataAccessException e) {
            log.warn("cost_leather_price no disponible (¿falta migration-costeo-productos.sql o migration-costeo-cuero-cinchos.sql?): {}", e.getMessage());
            return List.of();
        }
    }

    public LaborConfig laborConfig() {
        Map<String, String> cfg = new HashMap<>();
        jdbc.query("SELECT config_key, config_value FROM system_config WHERE config_key LIKE 'MANUFACTURING_%'",
                new MapSqlParameterSource(), rs -> {
                    cfg.put(rs.getString(1), rs.getString(2));
                });
        BigDecimal pMesas = dec(cfg.get(CFG_PAYROLL_MESAS));
        BigDecimal pCinchos = dec(cfg.get(CFG_PAYROLL_CINCHOS));
        BigDecimal pWarehouse = dec(cfg.get(CFG_PAYROLL_WAREHOUSE));
        Integer mMesas = integer(cfg.get(CFG_MINUTES_MESAS));
        Integer mCinchos = integer(cfg.get(CFG_MINUTES_CINCHOS));
        Integer tables = integer(cfg.get(CFG_TABLES_MESAS));

        BigDecimal hourlyMesas = hourly(nz(pMesas).add(nz(pWarehouse)),
                (mMesas == null || tables == null) ? 0 : (long) mMesas * tables);
        BigDecimal hourlyCinchosCfg = hourly(nz(pCinchos).add(nz(pWarehouse)), mCinchos == null ? 0 : mCinchos);

        // Regla que ya usaba el reporte de costos: la categoría CINCHOS (FOSS) manda si tiene sus propios datos
        String source = "Ajustes de manufactura (planilla cinchos + bodega ÷ minutos)";
        BigDecimal hourlyCinchos = hourlyCinchosCfg;
        List<Map<String, Object>> cat = jdbc.queryForList("""
                SELECT payroll_total, available_hours, number_of_tables, hourly_cost
                FROM product_category WHERE UPPER(TRIM(code)) = 'FOSS' LIMIT 1
                """, new MapSqlParameterSource());
        if (!cat.isEmpty()) {
            Map<String, Object> c = cat.get(0);
            BigDecimal payroll = (BigDecimal) c.get("payroll_total");
            BigDecimal minutes = (BigDecimal) c.get("available_hours");
            Integer catTables = c.get("number_of_tables") == null ? null : ((Number) c.get("number_of_tables")).intValue();
            BigDecimal catHourly = (BigDecimal) c.get("hourly_cost");
            if (payroll != null && payroll.signum() > 0 && minutes != null && minutes.signum() > 0
                    && catTables != null && catTables > 0) {
                hourlyCinchos = payroll.divide(minutes.multiply(BigDecimal.valueOf(catTables)), 6, RoundingMode.HALF_UP)
                        .multiply(BigDecimal.valueOf(60)).setScale(4, RoundingMode.HALF_UP);
                source = "Categoría CINCHOS (planilla ÷ minutos × mesas)";
            } else if (catHourly != null && catHourly.signum() > 0) {
                hourlyCinchos = catHourly.setScale(4, RoundingMode.HALF_UP);
                source = "Categoría CINCHOS (costo por hora fijo)";
            }
        }
        return new LaborConfig(pMesas, pCinchos, pWarehouse, mMesas, mCinchos, tables, hourlyMesas, hourlyCinchos,
                source);
    }

    // ------------------------------------------------------------------ cálculo

    public List<Computed> computeAll() {
        return computeAll(currentRates().rates());
    }

    public List<Computed> computeAll(Rates rates) {
        MapSqlParameterSource none = new MapSqlParameterSource();
        List<ProductMeta> products = jdbc.query("""
                SELECT p.id, p.code, p.name, p.status, p.sale_price, p.prd_time, p.leather_consumption,
                       c.code AS cat_code, c.name AS cat_name
                FROM product p LEFT JOIN product_category c ON c.id = p.category_id
                ORDER BY p.code
                """, none, (rs, i) -> new ProductMeta(rs.getLong("id"), rs.getString("code"), rs.getString("name"),
                rs.getString("status"), rs.getBigDecimal("sale_price"),
                rs.getBigDecimal("prd_time") == null ? null : rs.getBigDecimal("prd_time").doubleValue(),
                rs.getBigDecimal("leather_consumption"), rs.getString("cat_code"), rs.getString("cat_name")));

        Map<Long, MaterialInput> materials = new HashMap<>();
        jdbc.query("SELECT id, unit_cost, cost, COALESCE(is_primary_leather, FALSE) AS leather FROM material", none,
                rs -> {
                    long id = rs.getLong("id");
                    materials.put(id, new MaterialInput(id, rs.getBigDecimal("unit_cost"), rs.getBigDecimal("cost"),
                            rs.getBoolean("leather")));
                });

        // recetas: por producto, las activas; si no tiene activas, todas
        Map<Long, Map<Long, List<BomLine>>> active = new HashMap<>();
        Map<Long, Map<Long, List<BomLine>>> all = new HashMap<>();
        jdbc.query("""
                SELECT b.id AS bom_id, b.product_id, UPPER(COALESCE(b.status, '')) AS status,
                       bi.material_id, bi.quantity, bi.measurement
                FROM bom b JOIN bom_item bi ON bi.bom_id = b.id
                WHERE b.product_id IS NOT NULL
                """, none, rs -> {
            long productId = rs.getLong("product_id");
            long bomId = rs.getLong("bom_id");
            BomLine line = new BomLine(bomId, rs.getLong("material_id"), rs.getBigDecimal("quantity"),
                    rs.getBigDecimal("measurement"));
            all.computeIfAbsent(productId, k -> new HashMap<>()).computeIfAbsent(bomId, k -> new ArrayList<>()).add(line);
            if ("A".equals(rs.getString("status"))) {
                active.computeIfAbsent(productId, k -> new HashMap<>()).computeIfAbsent(bomId, k -> new ArrayList<>()).add(line);
            }
        });

        Map<Long, List<LeatherRecipe>> leather = new HashMap<>();
        jdbc.query("""
                SELECT pvl.product_id, pvl.color_id, pvl.qty_per_unit, pvl.leather_material_id,
                       m.sku AS leather_sku, li.avg_cost
                FROM product_variant_leather pvl
                LEFT JOIN material m ON m.id = pvl.leather_material_id
                LEFT JOIN leather_inventory li ON li.material_id = pvl.leather_material_id
                """, none, rs -> {
            leather.computeIfAbsent(rs.getLong("product_id"), k -> new ArrayList<>())
                    .add(new LeatherRecipe((Long) rs.getObject("color_id", Long.class),
                            (Long) rs.getObject("leather_material_id", Long.class), rs.getString("leather_sku"),
                            rs.getBigDecimal("qty_per_unit"), rs.getBigDecimal("avg_cost")));
        });

        Map<Long, BigDecimal> manual = new HashMap<>();
        Map<Long, String> manualNotes = new HashMap<>();
        try {
            jdbc.query("SELECT product_id, unit_cost, note FROM product_cost_override", none, rs -> {
                manual.put(rs.getLong("product_id"), rs.getBigDecimal("unit_cost"));
                manualNotes.put(rs.getLong("product_id"), rs.getString("note"));
            });
        } catch (DataAccessException e) {
            log.warn("product_cost_override no disponible: {}", e.getMessage());
        }

        List<Computed> result = new ArrayList<>(products.size());
        for (ProductMeta p : products) {
            Map<Long, List<BomLine>> boms = active.containsKey(p.id()) ? active.get(p.id()) : all.get(p.id());
            ProductInput input = new ProductInput(p.id(), p.code(), p.cincho(), p.prdTime(), p.leatherConsumption());
            Result r = ProductCostMath.compute(input, boms, materials, leather.get(p.id()), manual.get(p.id()), rates);
            result.add(new Computed(p, r, manualNotes.get(p.id())));
        }
        return result;
    }

    // ------------------------------------------------------------------ util

    static BigDecimal hourly(BigDecimal payroll, long minutes) {
        if (payroll == null || minutes <= 0) {
            return BigDecimal.ZERO.setScale(4);
        }
        return payroll.divide(BigDecimal.valueOf(minutes), 6, RoundingMode.HALF_UP).multiply(BigDecimal.valueOf(60))
                .setScale(4, RoundingMode.HALF_UP);
    }

    private static BigDecimal dec(String v) {
        try {
            return v == null || v.isBlank() ? null : new BigDecimal(v.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Integer integer(String v) {
        try {
            return v == null || v.isBlank() ? null : new BigDecimal(v.trim()).intValue();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }
}
