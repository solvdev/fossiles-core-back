package com.fossiles.fossilescorebackend.application.service.costing;

import com.fossiles.fossilescorebackend.application.dto.response.RecipeBulkDtos.*;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.LeatherRecipeCatalog;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.*;

/**
 * Recetas en lote: dónde se usa un material, reemplazarlo, cambiar cantidades, agregar o quitar en varios
 * productos, copiar una receta a otros productos y fijar el cuero por color. Solo toca recetas activas (status A).
 */
@Service
@RequiredArgsConstructor
public class RecipeBulkService {

    static final String ACTIVE = "A";
    static final int MAX_LINES = 5000;
    static final BigDecimal MAX_QTY = new BigDecimal("10000");

    private final NamedParameterJdbcTemplate jdbc;
    private final ProductCostingAccessGuard guard;
    private final LeatherRecipeCatalog leatherRecipeCatalog;

    private static final String LINE_SELECT = """
            SELECT bi.id AS bom_item_id, b.id AS bom_id, b.bom_name, c.name AS bom_color, p.id AS product_id,
                   p.code, p.name AS product_name, pc.name AS category, m.id AS material_id, m.sku,
                   m.name AS material_name, bi.quantity, bi.measurement, bi.measurement_unit,
                   COALESCE(m.unit_cost, m.cost) AS unit_cost
            FROM bom_item bi
            JOIN bom b ON b.id = bi.bom_id AND b.status = 'A'
            JOIN product p ON p.id = b.product_id
            LEFT JOIN product_category pc ON pc.id = p.category_id
            LEFT JOIN colors c ON c.id = b.color_id
            JOIN material m ON m.id = bi.material_id
            """;

    // ------------------------------------------------------------------ lectura

    @Transactional(readOnly = true)
    public List<RecipeLine> linesByMaterial(Long materialId) throws BusinessException {
        guard.assertCanView();
        if (materialId == null) {
            throw new BusinessException("Elija un material.");
        }
        return jdbc.query(LINE_SELECT + " WHERE bi.material_id = :m ORDER BY p.code, b.id",
                new MapSqlParameterSource("m", materialId), (rs, i) -> line(rs));
    }

    @Transactional(readOnly = true)
    public List<RecipeLine> linesByProduct(Long productId) throws BusinessException {
        guard.assertCanView();
        if (productId == null) {
            throw new BusinessException("Elija un producto.");
        }
        return jdbc.query(LINE_SELECT + " WHERE p.id = :p ORDER BY b.color_id NULLS FIRST, b.id, m.name",
                new MapSqlParameterSource("p", productId), (rs, i) -> line(rs));
    }

    @Transactional(readOnly = true)
    public List<ProductRecipeSummary> products() throws BusinessException {
        guard.assertCanView();
        return jdbc.query("""
                SELECT p.id, p.code, p.name, pc.name AS category, p.status,
                       COUNT(DISTINCT b.id) AS boms, COUNT(bi.id) AS items
                FROM product p
                LEFT JOIN product_category pc ON pc.id = p.category_id
                LEFT JOIN bom b ON b.product_id = p.id AND b.status = 'A'
                LEFT JOIN bom_item bi ON bi.bom_id = b.id
                WHERE p.code NOT LIKE 'SUM-%'
                GROUP BY p.id, p.code, p.name, pc.name, p.status
                ORDER BY p.code
                """, new MapSqlParameterSource(), (rs, i) -> new ProductRecipeSummary(rs.getLong("id"),
                rs.getString("code"), rs.getString("name"), rs.getString("category"), rs.getString("status"),
                rs.getInt("boms"), rs.getInt("items")));
    }

    // ------------------------------------------------------------------ cambios a líneas

    @Transactional
    public RecipeBulkResult replaceMaterial(ReplaceMaterialRequest req) throws BusinessException {
        guard.assertCanEdit();
        List<Long> ids = requireIds(req == null ? null : req.bomItemIds());
        Long to = req.toMaterialId();
        requireMaterial(to);
        BigDecimal qty = req.quantity() == null ? null : requireQty(req.quantity(), "La cantidad");
        Map<Long, LineRef> lines = loadLines(ids);
        List<String> warnings = new ArrayList<>();
        int changed = 0;
        int skipped = 0;
        for (LineRef l : lines.values()) {
            if (to.equals(l.materialId())) {
                skipped++;
                continue;
            }
            if (bomHasMaterial(l.bomId(), to)) {
                skipped++;
                warnings.add(l.code() + ": su receta ya tiene ese material; no se cambió esa línea.");
                continue;
            }
            MapSqlParameterSource p = params().addValue("to", to).addValue("id", l.id());
            String setQty = "";
            if (qty != null) {
                setQty = ", quantity = :q";
                p.addValue("q", qty);
            }
            changed += jdbc.update("UPDATE bom_item SET material_id = :to" + setQty
                    + ", updated_at = :now, updated_by = :u WHERE id = :id", p);
        }
        skipped += ids.size() - lines.size();
        return new RecipeBulkResult(changed, skipped, warnings);
    }

    @Transactional
    public RecipeBulkResult updateLines(UpdateLinesRequest req) throws BusinessException {
        guard.assertCanEdit();
        List<Long> ids = requireIds(req == null ? null : req.bomItemIds());
        if (req.quantity() == null && req.measurement() == null) {
            throw new BusinessException("Indique la cantidad o la medida.");
        }
        BigDecimal qty = req.quantity() == null ? null : requireQty(req.quantity(), "La cantidad");
        BigDecimal meas = req.measurement() == null ? null : requireQty(req.measurement(), "La medida");
        String unit = blankToNull(req.measurementUnit());
        MapSqlParameterSource p = params().addValue("ids", ids);
        StringBuilder set = new StringBuilder("updated_at = :now, updated_by = :u");
        if (qty != null) {
            set.append(", quantity = :q");
            p.addValue("q", qty);
        }
        if (meas != null) {
            set.append(", measurement = :m");
            p.addValue("m", meas);
            if (unit != null) {
                set.append(", measurement_unit = :mu");
                p.addValue("mu", unit);
            }
        }
        int changed = jdbc.update("UPDATE bom_item SET " + set
                + " WHERE id IN (:ids) AND bom_id IN (SELECT id FROM bom WHERE status = 'A')", p);
        return new RecipeBulkResult(changed, ids.size() - changed, List.of());
    }

    @Transactional
    public RecipeBulkResult removeLines(RemoveLinesRequest req) throws BusinessException {
        guard.assertCanEdit();
        List<Long> ids = requireIds(req == null ? null : req.bomItemIds());
        int changed = jdbc.update("""
                DELETE FROM bom_item WHERE id IN (:ids) AND bom_id IN (SELECT id FROM bom WHERE status = 'A')
                """, new MapSqlParameterSource("ids", ids));
        return new RecipeBulkResult(changed, ids.size() - changed, List.of());
    }

    @Transactional
    public RecipeBulkResult addMaterial(AddMaterialRequest req) throws BusinessException {
        guard.assertCanEdit();
        if (req == null || req.productIds() == null || req.productIds().isEmpty()) {
            throw new BusinessException("Elija al menos un producto.");
        }
        requireMaterial(req.materialId());
        BigDecimal qty = requireQty(req.quantity(), "La cantidad");
        BigDecimal meas = req.measurement() == null ? null : requireQty(req.measurement(), "La medida");
        String unit = meas == null ? null : blankToNull(req.measurementUnit());
        List<String> warnings = new ArrayList<>();
        int changed = 0;
        int skipped = 0;
        for (Long productId : new LinkedHashSet<>(req.productIds())) {
            for (Long bomId : activeBoms(productId, true, warnings)) {
                if (bomHasMaterial(bomId, req.materialId())) {
                    skipped++;
                    continue;
                }
                insertLine(bomId, req.materialId(), qty, meas, unit);
                changed++;
            }
        }
        return new RecipeBulkResult(changed, skipped, warnings);
    }

    @Transactional
    public RecipeBulkResult copyRecipe(CopyRecipeRequest req) throws BusinessException {
        guard.assertCanEdit();
        if (req == null || req.sourceBomId() == null) {
            throw new BusinessException("Elija la receta de origen.");
        }
        if (req.targetProductIds() == null || req.targetProductIds().isEmpty()) {
            throw new BusinessException("Elija al menos un producto destino.");
        }
        MapSqlParameterSource src = new MapSqlParameterSource("b", req.sourceBomId());
        List<Long> sourceProduct = jdbc.queryForList(
                "SELECT product_id FROM bom WHERE id = :b AND status = 'A'", src, Long.class);
        if (sourceProduct.isEmpty()) {
            throw new BusinessException("La receta de origen no existe o no está activa.");
        }
        List<Map<String, Object>> sourceLines = jdbc.queryForList("""
                SELECT material_id, quantity, measurement, measurement_unit FROM bom_item WHERE bom_id = :b ORDER BY id
                """, src);
        if (sourceLines.isEmpty()) {
            throw new BusinessException("La receta de origen no tiene materiales.");
        }
        List<String> warnings = new ArrayList<>();
        int changed = 0;
        int skipped = 0;
        for (Long productId : new LinkedHashSet<>(req.targetProductIds())) {
            if (productId.equals(sourceProduct.get(0))) {
                continue;
            }
            for (Long bomId : activeBoms(productId, true, warnings)) {
                if (bomId.equals(req.sourceBomId())) {
                    continue;
                }
                if (req.replace()) {
                    jdbc.update("DELETE FROM bom_item WHERE bom_id = :b", new MapSqlParameterSource("b", bomId));
                }
                for (Map<String, Object> l : sourceLines) {
                    Long materialId = ((Number) l.get("material_id")).longValue();
                    if (!req.replace() && bomHasMaterial(bomId, materialId)) {
                        skipped++;
                        continue;
                    }
                    insertLine(bomId, materialId, (BigDecimal) l.get("quantity"), (BigDecimal) l.get("measurement"),
                            (String) l.get("measurement_unit"));
                    changed++;
                }
            }
        }
        return new RecipeBulkResult(changed, skipped, warnings);
    }

    // ------------------------------------------------------------------ cuero por color

    @Transactional(readOnly = true)
    public List<LeatherRecipeRow> leatherRecipes() throws BusinessException {
        guard.assertCanView();
        Map<Long, List<LeatherColor>> colors = new HashMap<>();
        jdbc.query("""
                SELECT pvl.product_id, pvl.color_id, c.name AS color_name, pvl.leather_material_id,
                       m.name AS leather_name, pvl.qty_per_unit
                FROM product_variant_leather pvl
                LEFT JOIN colors c ON c.id = pvl.color_id
                LEFT JOIN material m ON m.id = pvl.leather_material_id
                ORDER BY c.name NULLS FIRST
                """, new MapSqlParameterSource(), rs -> {
            colors.computeIfAbsent(rs.getLong("product_id"), k -> new ArrayList<>()).add(new LeatherColor(
                    (Long) rs.getObject("color_id", Long.class), rs.getString("color_name"),
                    rs.getLong("leather_material_id"), rs.getString("leather_name"), rs.getBigDecimal("qty_per_unit")));
        });
        return jdbc.query("""
                SELECT p.id, p.code, p.name, pc.name AS category, p.status, p.leather_consumption
                FROM product p
                LEFT JOIN product_category pc ON pc.id = p.category_id
                WHERE p.code NOT LIKE 'SUM-%'
                ORDER BY p.code
                """, new MapSqlParameterSource(), (rs, i) -> new LeatherRecipeRow(rs.getLong("id"),
                rs.getString("code"), rs.getString("name"), rs.getString("category"), rs.getString("status"),
                rs.getBigDecimal("leather_consumption"), colors.getOrDefault(rs.getLong("id"), List.of())));
    }

    @Transactional
    public RecipeBulkResult updateLeather(LeatherBulkRequest req) throws BusinessException {
        guard.assertCanEdit();
        if (req == null || req.updates() == null || req.updates().isEmpty()) {
            throw new BusinessException("No hay cambios de cuero.");
        }
        if (req.updates().size() > MAX_LINES) {
            throw new BusinessException("Demasiados cambios en una sola vez (máximo " + MAX_LINES + ").");
        }
        int changed = 0;
        int skipped = 0;
        for (LeatherUpdate u : req.updates()) {
            if (u == null || u.productId() == null) {
                skipped++;
                continue;
            }
            BigDecimal qty = requireQty(u.qtyPerUnit(), "Los pie² por unidad");
            MapSqlParameterSource p = new MapSqlParameterSource("p", u.productId()).addValue("q", qty);
            if (u.allColors()) {
                int n = jdbc.update("UPDATE product_variant_leather SET qty_per_unit = :q WHERE product_id = :p", p);
                jdbc.update("UPDATE product SET leather_consumption = :q WHERE id = :p", p);
                changed += Math.max(n, 1);
            } else {
                int n = u.colorId() == null
                        ? jdbc.update("""
                        UPDATE product_variant_leather SET qty_per_unit = :q WHERE product_id = :p AND color_id IS NULL
                        """, p)
                        : jdbc.update("""
                        UPDATE product_variant_leather SET qty_per_unit = :q WHERE product_id = :p AND color_id = :c
                        """, p.addValue("c", u.colorId()));
                if (n == 0) {
                    skipped++;
                } else {
                    changed += n;
                }
            }
        }
        leatherRecipeCatalog.evict();
        return new RecipeBulkResult(changed, skipped, List.of());
    }

    // ------------------------------------------------------------------ helpers

    record LineRef(Long id, Long bomId, Long materialId, String code) {
    }

    private static RecipeLine line(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new RecipeLine(rs.getLong("bom_item_id"), rs.getLong("bom_id"), rs.getString("bom_name"),
                rs.getString("bom_color"), rs.getLong("product_id"), rs.getString("code"),
                rs.getString("product_name"), rs.getString("category"), rs.getLong("material_id"),
                rs.getString("sku"), rs.getString("material_name"), rs.getBigDecimal("quantity"),
                rs.getBigDecimal("measurement"), rs.getString("measurement_unit"), rs.getBigDecimal("unit_cost"));
    }

    private Map<Long, LineRef> loadLines(List<Long> ids) {
        Map<Long, LineRef> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT bi.id, bi.bom_id, bi.material_id, p.code
                FROM bom_item bi JOIN bom b ON b.id = bi.bom_id AND b.status = 'A'
                JOIN product p ON p.id = b.product_id
                WHERE bi.id IN (:ids)
                """, new MapSqlParameterSource("ids", ids), rs -> {
            out.put(rs.getLong("id"), new LineRef(rs.getLong("id"), rs.getLong("bom_id"), rs.getLong("material_id"),
                    rs.getString("code")));
        });
        return out;
    }

    /** Recetas activas del producto; si no tiene y create = true, crea una general («RECETA código»). */
    private List<Long> activeBoms(Long productId, boolean create, List<String> warnings) {
        MapSqlParameterSource p = new MapSqlParameterSource("p", productId);
        List<Long> boms = jdbc.queryForList(
                "SELECT id FROM bom WHERE product_id = :p AND status = 'A' ORDER BY color_id NULLS FIRST, id", p,
                Long.class);
        if (!boms.isEmpty() || !create) {
            return boms;
        }
        List<String> code = jdbc.queryForList("SELECT code FROM product WHERE id = :p", p, String.class);
        if (code.isEmpty()) {
            warnings.add("Producto " + productId + " no existe.");
            return List.of();
        }
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update("""
                INSERT INTO bom (bom_name, product_id, status, created_at, created_by, updated_at, updated_by)
                VALUES (:name, :p, 'A', :now, :u, :now, :u)
                """, params().addValue("name", "RECETA " + code.get(0)).addValue("p", productId), kh,
                new String[]{"id"});
        warnings.add(code.get(0) + ": no tenía receta; se creó una.");
        return List.of(Objects.requireNonNull(kh.getKey()).longValue());
    }

    private void insertLine(Long bomId, Long materialId, BigDecimal qty, BigDecimal meas, String unit) {
        jdbc.update("""
                INSERT INTO bom_item (bom_id, material_id, quantity, measurement, measurement_unit,
                                      created_at, created_by, updated_at, updated_by)
                VALUES (:b, :m, :q, :meas, :mu, :now, :u, :now, :u)
                """, params().addValue("b", bomId).addValue("m", materialId).addValue("q", qty)
                .addValue("meas", meas).addValue("mu", unit));
    }

    private boolean bomHasMaterial(Long bomId, Long materialId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM bom_item WHERE bom_id = :b AND material_id = :m",
                new MapSqlParameterSource("b", bomId).addValue("m", materialId), Integer.class);
        return n != null && n > 0;
    }

    private void requireMaterial(Long materialId) throws BusinessException {
        if (materialId == null) {
            throw new BusinessException("Elija el material.");
        }
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM material WHERE id = :m",
                new MapSqlParameterSource("m", materialId), Integer.class);
        if (n == null || n == 0) {
            throw new BusinessException("El material no existe.");
        }
    }

    private MapSqlParameterSource params() {
        return new MapSqlParameterSource("now", Timestamp.valueOf(GuatemalaDateTime.now()))
                .addValue("u", guard.currentUserId());
    }

    static List<Long> requireIds(List<Long> ids) throws BusinessException {
        if (ids == null || ids.isEmpty()) {
            throw new BusinessException("Elija al menos una línea de receta.");
        }
        List<Long> clean = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (clean.isEmpty()) {
            throw new BusinessException("Elija al menos una línea de receta.");
        }
        if (clean.size() > MAX_LINES) {
            throw new BusinessException("Demasiadas líneas en una sola vez (máximo " + MAX_LINES + ").");
        }
        return clean;
    }

    static BigDecimal requireQty(BigDecimal value, String label) throws BusinessException {
        if (value == null || value.signum() <= 0) {
            throw new BusinessException(label + " debe ser mayor que 0.");
        }
        if (value.compareTo(MAX_QTY) > 0) {
            throw new BusinessException(label + " es demasiado grande.");
        }
        return value;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
