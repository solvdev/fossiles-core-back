package com.fossiles.fossilescorebackend.application.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.dto.response.KardexValuedResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KardexValuedResponse.Row;
import com.fossiles.fossilescorebackend.application.dto.response.KardexValuedResponse.Summary;
import com.fossiles.fossilescorebackend.application.dto.response.KardexValuedResponse.TypeCount;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.costing.ProductCostingAccessGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Kardex valorizado con paginación, filtros y totales en SQL (sin N+1).
 * <p>
 * Producto terminado: cada fila se valora con el costo de la versión de costos vigente en la fecha del movimiento,
 * con la misma regla que el costo de lo vendido ({@code KioskCostOfSalesService}): la versión de fecha más reciente
 * &lt;= movimiento (antes de la primera versión, la primera); costo del color si existe, si no el del producto
 * (color null). Empaques (código SUM*) no tienen costo. Sin versión o sin costo, la fila queda «sin costo».
 * <p>
 * Materiales: costo actual del material ({@code unit_cost}, y si es 0 o null, {@code cost}).
 * <p>
 * Saldo: la cantidad de cada movimiento ya viene con signo (después = antes + cantidad); una fila del kardex
 * activo «no cuadra» si su saldo anterior no es el saldo que dejó el movimiento previo de la misma serie
 * (producto + ubicación + color, o material), o si antes + cantidad ≠ después. Lo archivado por limpiezas no se
 * marca: se muestra como estaba.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class KardexValuationService {

    public static final int MAX_PAGE_SIZE = 500;
    /** Para el Excel: todo lo filtrado en una sola página. */
    public static final int MAX_EXPORT_SIZE = 50_000;

    public static final Set<String> DIRECTIONS = Set.of("IN", "OUT", "ADJUST");

    /** Qué parte del kardex de producto se consulta. */
    public enum Scope {
        /** Kardex activo más lo archivado por limpiezas, con la línea de corte (lo normal). */
        ALL,
        /** Solo el kardex activo. */
        ACTIVE,
        /** Solo lo archivado, con la línea de corte (Kardex histórico). */
        ARCHIVED
    }

    public record Filter(
            Long itemId,
            Long locationId,
            String movementType,
            String direction,
            LocalDate from,
            LocalDate to,
            String search,
            String archiveReference,
            Scope scope,
            boolean ascending,
            int page,
            int size,
            /** Solo los movimientos del kardex activo cuyo saldo no cuadra. */
            boolean breaksOnly) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final ProductCostingAccessGuard costGuard;
    private final ObjectMapper objectMapper;

    // ------------------------------------------------------------------ producto terminado

    public KardexValuedResponse.Page products(Filter f) throws BusinessException {
        validate(f);
        boolean visible = canViewProductCosts();
        boolean costTables = visible && costTablesExist();
        boolean versions = costTables && hasVersions();
        MapSqlParameterSource params = new MapSqlParameterSource();
        String ctes = productCtes(f, versions, params);
        String note;
        if (!visible) {
            note = "No tiene permiso para ver costos de producto (Costeo de productos).";
        } else if (!versions) {
            note = "Aún no hay versiones de costo guardadas en Costeo de productos: los movimientos quedan sin costo.";
        } else {
            note = "Costo unitario = costo del producto (o de su color) en la versión de costos vigente en la fecha "
                    + "del movimiento. Empaques sin costo.";
        }
        return run(ctes, f, params, visible, note);
    }

    // ------------------------------------------------------------------ materiales

    public KardexValuedResponse.Page materials(Filter f) throws BusinessException {
        validate(f);
        MapSqlParameterSource params = new MapSqlParameterSource();
        String ctes = materialCtes(f, params);
        return run(ctes, f, params, true,
                "Costo unitario = costo actual del material (costo promedio; si no hay, el costo de compra).");
    }

    // ------------------------------------------------------------------ SQL

    /**
     * CTE {@code w}: una fila por movimiento con columnas comunes (item_id, location_id, color_id, ...),
     * dirección, saldo previo de la serie (prev_after), si es empaque (pkg), costo unitario (uc) y su versión.
     */
    private String productCtes(Filter f, boolean withCost, MapSqlParameterSource params) {
        StringBuilder where = new StringBuilder();
        if (f.itemId() != null) {
            where.append(" AND x.product_id = :itemId");
            params.addValue("itemId", f.itemId());
        }
        if (f.locationId() != null) {
            where.append(" AND x.location_id = :locationId");
            params.addValue("locationId", f.locationId());
        }
        String cond = where.length() == 0 ? "TRUE" : where.substring(5);
        Scope scope = f.scope() == null ? Scope.ALL : f.scope();
        boolean active = scope != Scope.ARCHIVED;
        boolean archived = scope != Scope.ACTIVE;
        String histCond = cond;
        if (archived && f.archiveReference() != null && !f.archiveReference().isBlank()) {
            histCond = cond + " AND x.archive_reference = :archiveReference";
            params.addValue("archiveReference", f.archiveReference().trim());
        }

        List<String> parts = new ArrayList<>();
        if (active) {
            parts.add("""
                    SELECT x.id, x.product_id AS item_id, x.location_id, x.color_id, x.size_label, x.movement_type,
                           x.quantity, x.quantity_before, x.quantity_after, x.reference_type, x.reference_id,
                           x.reference_number, x.description, x.movement_date, CAST(NULL AS varchar) AS archive_reference
                    FROM product_inventory_kardex x WHERE %s""".formatted(cond));
        }
        if (archived) {
            parts.add("""
                    SELECT h.id, h.product_id AS item_id, h.location_id, h.color_id, h.size_label, h.movement_type,
                           h.quantity, h.quantity_before, h.quantity_after, h.reference_type, h.reference_id,
                           h.reference_number, h.description, h.movement_date, h.archive_reference
                    FROM hist h""");
            // Línea de corte: la limpieza dejó la bodega en 0 (igual que ProductKardexHistoricoService).
            parts.add("""
                    SELECT -l.id, l.product_id, l.location_id, l.color_id, CAST(NULL AS varchar), 'CORTE_INVENTARIO',
                           -l.quantity_after, l.quantity_after, CAST(0 AS numeric), 'LIMPIEZA', CAST(NULL AS bigint),
                           l.archive_reference,
                           'Corte de inventario: la bodega quedó en 0 y se volvió a cargar con el conteo físico.',
                           CASE WHEN l.archived_at > l.movement_date THEN l.archived_at
                                ELSE l.movement_date + INTERVAL '1 second' END,
                           l.archive_reference
                    FROM (SELECT DISTINCT ON (product_id, location_id, color_id, archive_reference) *
                          FROM hist
                          ORDER BY product_id, location_id, color_id, archive_reference, movement_date DESC, id DESC) l
                    WHERE l.quantity_after IS NOT NULL AND l.quantity_after <> 0""");
        }

        StringBuilder sql = new StringBuilder("WITH ");
        if (withCost) {
            sql.append("""
                    vv AS (SELECT DISTINCT ON (effective_from) id, effective_from
                           FROM product_cost_version ORDER BY effective_from, id DESC),
                    vr AS (SELECT id, effective_from,
                                  CASE WHEN ROW_NUMBER() OVER (ORDER BY effective_from) = 1 THEN DATE '1900-01-01'
                                       ELSE effective_from END AS vfrom,
                                  COALESCE(LEAD(effective_from) OVER (ORDER BY effective_from), DATE '9999-12-31') AS vto
                           FROM vv),
                    """);
        }
        if (archived) {
            sql.append("hist AS (SELECT * FROM product_inventory_kardex_historico x WHERE ")
                    .append(histCond).append("),\n");
        }
        sql.append("base AS (").append(String.join("\nUNION ALL\n", parts)).append("),\n");
        sql.append("""
                w AS (
                    SELECT b.*, p.code AS item_code, p.name AS item_name, c.name AS color_name,
                           lo.code AS location_code, lo.name AS location_name,
                           CAST(NULL AS varchar) AS uom_code, CAST(NULL AS varchar) AS uom_name,
                           %s AS direction,
                           LAG(b.quantity_after) OVER (PARTITION BY b.item_id, b.location_id, b.color_id
                                                       ORDER BY b.movement_date, b.id) AS prev_after,
                           UPPER(COALESCE(p.code, '')) LIKE 'SUM%%' AS pkg,
                           %s
                    FROM base b
                    LEFT JOIN product p ON p.id = b.item_id
                    LEFT JOIN colors c ON c.id = b.color_id
                    LEFT JOIN locations lo ON lo.id = b.location_id
                    %s)
                """.formatted(DIRECTION_SQL,
                withCost
                        ? "vr.effective_from AS cost_from, CASE WHEN UPPER(COALESCE(p.code, '')) LIKE 'SUM%' THEN NULL "
                        + "ELSE NULLIF(COALESCE(pcc.total_cost, pcd.total_cost), 0) END AS uc"
                        : "CAST(NULL AS date) AS cost_from, CAST(NULL AS numeric) AS uc",
                withCost ? """
                        LEFT JOIN vr ON CAST(b.movement_date AS date) >= vr.vfrom AND CAST(b.movement_date AS date) < vr.vto
                        LEFT JOIN product_cost pcd ON pcd.version_id = vr.id AND pcd.product_id = b.item_id
                                                  AND COALESCE(pcd.color_id, 0) = 0
                        LEFT JOIN product_cost pcc ON pcc.version_id = vr.id AND pcc.product_id = b.item_id
                                                  AND b.color_id IS NOT NULL AND COALESCE(pcc.color_id, 0) = b.color_id"""
                        : ""));
        return sql.toString();
    }

    private String materialCtes(Filter f, MapSqlParameterSource params) {
        String cond = "TRUE";
        if (f.itemId() != null) {
            cond = "k.material_id = :itemId";
            params.addValue("itemId", f.itemId());
        }
        return """
                WITH w AS (
                    SELECT k.id, k.material_id AS item_id, CAST(NULL AS bigint) AS location_id,
                           CAST(NULL AS bigint) AS color_id, CAST(NULL AS varchar) AS size_label, k.movement_type,
                           k.quantity, k.quantity_before, k.quantity_after, k.reference_type, k.reference_id,
                           k.reference_number, k.description, k.movement_date, CAST(NULL AS varchar) AS archive_reference,
                           m.sku AS item_code, m.name AS item_name, CAST(NULL AS varchar) AS color_name,
                           CAST(NULL AS varchar) AS location_code, CAST(NULL AS varchar) AS location_name,
                           u.code AS uom_code, u.name AS uom_name,
                           %s AS direction,
                           LAG(k.quantity_after) OVER (PARTITION BY k.material_id ORDER BY k.movement_date, k.id) AS prev_after,
                           FALSE AS pkg,
                           CAST(NULL AS date) AS cost_from,
                           COALESCE(NULLIF(m.unit_cost, 0), NULLIF(m.cost, 0)) AS uc
                    FROM material_inventory_kardex k
                    LEFT JOIN material m ON m.id = k.material_id
                    LEFT JOIN uom u ON u.id = COALESCE(m.manufacturing_uom_id, m.uom_id)
                    WHERE %s)
                """.formatted(DIRECTION_SQL.replace("b.", "k."), cond);
    }

    /** Ajuste puro y corte de inventario son «ajuste»; lo demás según el signo (ya verificado por tipo). */
    private static final String DIRECTION_SQL = """
            CASE WHEN b.movement_type IN ('ADJUSTMENT', 'CORTE_INVENTARIO') THEN 'ADJUST'
                 WHEN b.quantity > 0 THEN 'IN' WHEN b.quantity < 0 THEN 'OUT' ELSE 'ADJUST' END""";

    private static final String BREAK_SQL = """
            (w.archive_reference IS NULL AND (
                (w.prev_after IS NOT NULL AND w.quantity_before IS NOT NULL AND w.prev_after <> w.quantity_before)
                OR (w.quantity_before IS NOT NULL AND w.quantity_after IS NOT NULL
                    AND w.quantity_before + w.quantity <> w.quantity_after)))""";

    private KardexValuedResponse.Page run(String ctes, Filter f, MapSqlParameterSource params, boolean costsVisible,
                                          String note) {
        String dateCond = dateCondition(f, params);
        StringBuilder rowCond = new StringBuilder(dateCond);
        if (f.movementType() != null && !f.movementType().isBlank()) {
            rowCond.append(" AND w.movement_type = :movementType");
            params.addValue("movementType", f.movementType().trim());
        }
        if (f.direction() != null && !f.direction().isBlank()) {
            rowCond.append(" AND w.direction = :direction");
            params.addValue("direction", f.direction().trim().toUpperCase(Locale.ROOT));
        }
        if (f.breaksOnly()) {
            rowCond.append(" AND ").append(BREAK_SQL);
        }
        String q = normalizeSearch(f.search());
        if (!q.isEmpty()) {
            rowCond.append(" AND translate(lower(concat_ws(' ', w.item_code, w.item_name, w.color_name, w.size_label,"
                    + " w.location_code, w.location_name, w.reference_number, w.reference_type, w.description,"
                    + " w.archive_reference)), 'áéíóúüñ', 'aeiouun') LIKE :q");
            params.addValue("q", "%" + q + "%");
        }
        String allCtes = ctes + ",\nf AS (SELECT w.*, " + BREAK_SQL + " AS brk FROM w WHERE " + rowCond + "),\n"
                + "d AS (SELECT w.* FROM w WHERE " + dateCond + ")\n";

        int size = f.size();
        int page = f.page();
        params.addValue("limit", size).addValue("offset", (long) page * size);
        String order = f.ascending() ? "f.movement_date, f.id" : "f.movement_date DESC, f.id DESC";

        List<Row> rows = jdbc.query(allCtes + "SELECT f.* FROM f ORDER BY " + order + " LIMIT :limit OFFSET :offset",
                params, (rs, i) -> toRow(rs, costsVisible));

        Map<String, Object> agg = jdbc.queryForMap(allCtes + """
                SELECT a.*, o.*, c.*,
                       (SELECT json_agg(json_build_object('type', t.movement_type, 'direction', t.direction, 'count', t.n)
                                        ORDER BY t.n DESC)
                        FROM (SELECT movement_type, direction, COUNT(*) AS n FROM w GROUP BY 1, 2) t) AS types
                FROM (SELECT COUNT(*) AS cnt,
                             COALESCE(SUM(quantity) FILTER (WHERE quantity > 0), 0) AS tin,
                             COALESCE(SUM(-quantity) FILTER (WHERE quantity < 0), 0) AS tout,
                             COALESCE(SUM(quantity * uc) FILTER (WHERE quantity > 0), 0) AS vin,
                             COALESCE(SUM(-quantity * uc) FILTER (WHERE quantity < 0), 0) AS vout,
                             COUNT(*) FILTER (WHERE quantity <> 0 AND uc IS NULL AND NOT pkg) AS nocost,
                             COUNT(*) FILTER (WHERE brk) AS breaks,
                             MIN(movement_date) AS dfrom, MAX(movement_date) AS dto
                      FROM f) a,
                     (SELECT COALESCE(SUM(quantity_before), 0) AS opening,
                             COALESCE(SUM(quantity_before * uc), 0) AS opening_value
                      FROM (SELECT DISTINCT ON (item_id, location_id, color_id) quantity_before, uc FROM d
                            ORDER BY item_id, location_id, color_id, movement_date, id) x) o,
                     (SELECT COALESCE(SUM(quantity_after), 0) AS closing,
                             COALESCE(SUM(quantity_after * uc), 0) AS closing_value,
                             COUNT(*) FILTER (WHERE quantity_after <> 0 AND uc IS NULL AND NOT pkg) AS closing_nocost,
                             COUNT(*) AS series
                      FROM (SELECT DISTINCT ON (item_id, location_id, color_id) quantity_after, uc, pkg FROM d
                            ORDER BY item_id, location_id, color_id, movement_date DESC, id DESC) y) c
                """, params);

        long total = num(agg.get("cnt")).longValue();
        List<TypeCount> types = parseTypes(agg.get("types"));
        Map<String, Long> byDirection = new LinkedHashMap<>();
        byDirection.put("IN", 0L);
        byDirection.put("OUT", 0L);
        byDirection.put("ADJUST", 0L);
        types.forEach(t -> byDirection.merge(t.getDirection(), t.getCount(), Long::sum));

        Summary summary = Summary.builder()
                .count(total)
                .totalIn(num(agg.get("tin")))
                .totalOut(num(agg.get("tout")))
                .valueIn(costsVisible ? money(agg.get("vin")) : null)
                .valueOut(costsVisible ? money(agg.get("vout")) : null)
                .from(ts(agg.get("dfrom")))
                .to(ts(agg.get("dto")))
                .series(num(agg.get("series")).longValue())
                .opening(num(agg.get("opening")))
                .openingValue(costsVisible ? money(agg.get("opening_value")) : null)
                .closing(num(agg.get("closing")))
                .closingValue(costsVisible ? money(agg.get("closing_value")) : null)
                .closingWithoutCost(costsVisible ? num(agg.get("closing_nocost")).longValue() : 0)
                .withoutCost(costsVisible ? num(agg.get("nocost")).longValue() : 0)
                .balanceBreaks(num(agg.get("breaks")).longValue())
                .build();

        return KardexValuedResponse.Page.builder()
                .content(rows)
                .totalElements(total)
                .totalPages(size == 0 ? 0 : (int) ((total + size - 1) / size))
                .number(page)
                .size(size)
                .summary(summary)
                .types(types)
                .directionCounts(byDirection)
                .costsVisible(costsVisible)
                .costNote(note)
                .build();
    }

    private static String dateCondition(Filter f, MapSqlParameterSource params) {
        StringBuilder sb = new StringBuilder("TRUE");
        if (f.from() != null) {
            sb.append(" AND w.movement_date >= :fromTs");
            params.addValue("fromTs", Timestamp.valueOf(f.from().atStartOfDay()));
        }
        if (f.to() != null) {
            sb.append(" AND w.movement_date < :toTs");
            params.addValue("toTs", Timestamp.valueOf(f.to().plusDays(1).atStartOfDay()));
        }
        return sb.toString();
    }

    private Row toRow(ResultSet rs, boolean costsVisible) throws SQLException {
        BigDecimal qty = rs.getBigDecimal("quantity");
        BigDecimal after = rs.getBigDecimal("quantity_after");
        BigDecimal uc = costsVisible ? rs.getBigDecimal("uc") : null;
        boolean pkg = rs.getBoolean("pkg");
        String source = null;
        if (costsVisible) {
            if (pkg) {
                source = KardexValuedResponse.COST_PACKAGING;
            } else if (uc != null) {
                source = rs.getObject("cost_from") != null ? KardexValuedResponse.COST_VERSION
                        : KardexValuedResponse.COST_MATERIAL;
            }
        }
        Date costFrom = rs.getDate("cost_from");
        boolean brk = rs.getBoolean("brk");
        return Row.builder()
                .id(rs.getLong("id"))
                .itemId(longOrNull(rs, "item_id"))
                .itemCode(rs.getString("item_code"))
                .itemName(rs.getString("item_name"))
                .uomCode(rs.getString("uom_code"))
                .uomName(rs.getString("uom_name"))
                .locationId(longOrNull(rs, "location_id"))
                .locationCode(rs.getString("location_code"))
                .locationName(rs.getString("location_name"))
                .colorId(longOrNull(rs, "color_id"))
                .colorName(rs.getString("color_name"))
                .sizeLabel(rs.getString("size_label"))
                .movementType(rs.getString("movement_type"))
                .direction(rs.getString("direction"))
                .quantity(qty)
                .quantityBefore(rs.getBigDecimal("quantity_before"))
                .quantityAfter(after)
                .referenceType(rs.getString("reference_type"))
                .referenceId(longOrNull(rs, "reference_id"))
                .referenceNumber(rs.getString("reference_number"))
                .description(rs.getString("description"))
                .movementDate(rs.getTimestamp("movement_date").toLocalDateTime())
                .archiveReference(rs.getString("archive_reference"))
                .unitCost(pkg && costsVisible ? BigDecimal.ZERO : uc)
                .movementValue(uc != null && qty != null ? money(qty.abs().multiply(uc)) : null)
                .balanceValue(uc != null && after != null ? money(after.multiply(uc)) : null)
                .costSource(source)
                .costFrom(costsVisible && costFrom != null ? costFrom.toLocalDate() : null)
                .balanceBreak(brk)
                .previousBalance(brk ? rs.getBigDecimal("prev_after") : null)
                .build();
    }

    // ------------------------------------------------------------------ apoyo

    private static void validate(Filter f) throws BusinessException {
        if (f.size() < 1 || f.size() > MAX_EXPORT_SIZE) {
            throw new BusinessException("El tamaño de página debe estar entre 1 y " + MAX_EXPORT_SIZE + ".");
        }
        if (f.page() < 0) {
            throw new BusinessException("La página no puede ser negativa.");
        }
        if (f.from() != null && f.to() != null && f.from().isAfter(f.to())) {
            throw new BusinessException("La fecha inicial no puede ser posterior a la final.");
        }
        if (f.direction() != null && !f.direction().isBlank()
                && !DIRECTIONS.contains(f.direction().trim().toUpperCase(Locale.ROOT))) {
            throw new BusinessException("Dirección no válida: use IN, OUT o ADJUST.");
        }
    }

    /** Mismos permisos que el costo de lo vendido: Costeo de productos (ver/editar), Finanzas de kioscos o admin. */
    private boolean canViewProductCosts() {
        try {
            costGuard.assertCanViewCostOfSales();
            return true;
        } catch (BusinessException e) {
            return false;
        }
    }

    /** Sin migration-costeo-productos.sql el kardex sigue funcionando, solo que sin costos. */
    private boolean costTablesExist() {
        try {
            Boolean ok = jdbc.queryForObject(
                    "SELECT to_regclass('public.product_cost') IS NOT NULL AND to_regclass('public.product_cost_version') IS NOT NULL",
                    new MapSqlParameterSource(), Boolean.class);
            return Boolean.TRUE.equals(ok);
        } catch (DataAccessException e) {
            return false;
        }
    }

    private boolean hasVersions() {
        Boolean any = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM product_cost_version)",
                new MapSqlParameterSource(), Boolean.class);
        return Boolean.TRUE.equals(any);
    }

    private List<TypeCount> parseTypes(Object json) {
        if (json == null) {
            return List.of();
        }
        try {
            List<Map<String, Object>> list = objectMapper.readValue(json.toString(), new TypeReference<>() {
            });
            List<TypeCount> out = new ArrayList<>(list.size());
            for (Map<String, Object> m : list) {
                out.add(TypeCount.builder()
                        .type(String.valueOf(m.get("type")))
                        .direction(String.valueOf(m.get("direction")))
                        .count(num(m.get("count")).longValue())
                        .build());
            }
            return out;
        } catch (Exception e) {
            log.warn("No se pudieron leer los tipos del kardex: {}", e.getMessage());
            return List.of();
        }
    }

    /** Minúsculas y sin tildes, como lo compara el SQL. */
    static String normalizeSearch(String value) {
        if (value == null) {
            return "";
        }
        String v = value.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) {
            return "";
        }
        v = v.replace("ñ", "\u0001");
        v = Normalizer.normalize(v, Normalizer.Form.NFD).replaceAll("\\p{M}", "");
        v = v.replace("\u0001", "n");
        // % y _ se buscan literal.
        return v.replace("\\", "").replace("%", "").replace("_", "");
    }

    private static Long longOrNull(ResultSet rs, String col) throws SQLException {
        long v = rs.getLong(col);
        return rs.wasNull() ? null : v;
    }

    private static BigDecimal num(Object o) {
        if (o == null) {
            return BigDecimal.ZERO;
        }
        if (o instanceof BigDecimal b) {
            return b;
        }
        if (o instanceof Number n) {
            return new BigDecimal(n.toString());
        }
        return new BigDecimal(o.toString());
    }

    private static BigDecimal money(Object o) {
        return num(o).setScale(2, java.math.RoundingMode.HALF_UP);
    }

    private static java.time.LocalDateTime ts(Object o) {
        if (o instanceof Timestamp t) {
            return t.toLocalDateTime();
        }
        if (o instanceof java.time.LocalDateTime l) {
            return l;
        }
        return null;
    }
}
