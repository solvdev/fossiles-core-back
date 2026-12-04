package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.response.LeatherControlDtos.*;
import com.fossiles.fossilescorebackend.application.dto.response.LeatherQueueTaskResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.costing.ProductCostMath;
import com.fossiles.fossilescorebackend.application.service.costing.ProductCostingService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Control de Cuero: lecturas agregadas en SQL (sin una consulta por fila) para la pantalla
 * {@code /leather-inventory}. La existencia ({@code stockValue}) es pies² × promedio móvil, a 2 decimales;
 * si el cuero no tiene promedio, se usa el de la lista (cinchos aparte). Las entregas del periodo siguen
 * al precio de lista: no se recostean salidas ya registradas.
 *
 * <p>El saldo del kardex se ancla a la existencia actual ({@code leather_inventory}) y se reconstruye
 * hacia atrás con los movimientos vigentes (ENTRADA suma, SALIDA resta; los ANULADO no mueven porque
 * su reversa ya devolvió el saldo). Así el saldo final siempre coincide con la existencia aunque haya
 * cargas iniciales sin movimiento.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LeatherControlService {

    static final int MAX_PAGE_SIZE = 10_000;
    private static final int COVERAGE_WINDOW_DAYS = 90;
    private static final BigDecimal ZERO = BigDecimal.ZERO;

    private final NamedParameterJdbcTemplate jdbc;
    private final ProductCostingService productCostingService;
    private final LeatherRequisitionService leatherRequisitionService;

    // ─── Precio ───────────────────────────────────────────────────────────────

    /** Mismo precio que {@code GET /api/product-costing/leather-price}. */
    public Price price() {
        try {
            Map<String, Object> raw = productCostingService.leatherPrice();
            BigDecimal p = toBig(raw.get("pricePerSqft"));
            boolean def = Boolean.TRUE.equals(raw.get("isDefault"));
            BigDecimal cp = toBig(raw.get("cinchoPricePerSqft"));
            boolean cDef = Boolean.TRUE.equals(raw.get("cinchoIsDefault"));
            return new Price(p == null ? ZERO : p, def, toCount(raw.get("suppliers")),
                    cp == null ? ZERO : cp, cDef, toCount(raw.get("cinchoSuppliers")));
        } catch (RuntimeException e) {
            log.warn("Precio del cuero no disponible: {}", e.getMessage());
            return new Price(ZERO, true, 0L, ZERO, true, 0L);
        }
    }

    private static long toCount(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
    }

    private static BigDecimal priceFor(Price price, String materialName) {
        return price.forCincho(ProductCostMath.isCinchoLeatherName(materialName));
    }

    // ─── Resumen ──────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Overview overview(LocalDate from, LocalDate to) throws BusinessException {
        LocalDate[] range = range(from, to);
        from = range[0];
        to = range[1];
        Price price = price();

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("from", from).addValue("to", to)
                .addValue("since", LocalDate.now().minusDays(COVERAGE_WINDOW_DAYS));

        List<Object[]> base = jdbc.query("""
                WITH mv AS (
                    SELECT material_id,
                           SUM(quantity) FILTER (WHERE movement_type = 'ENTRADA' AND movement_date BETWEEN :from AND :to) AS rec,
                           SUM(COALESCE(total_cost, quantity * unit_cost))
                               FILTER (WHERE movement_type = 'ENTRADA' AND movement_date BETWEEN :from AND :to) AS rec_cost,
                           SUM(quantity) FILTER (WHERE movement_type = 'SALIDA' AND movement_date BETWEEN :from AND :to) AS del,
                           COUNT(*) FILTER (WHERE movement_type = 'ENTRADA' AND movement_date BETWEEN :from AND :to) AS n_rec,
                           COUNT(*) FILTER (WHERE movement_type = 'SALIDA' AND movement_date BETWEEN :from AND :to) AS n_del,
                           SUM(quantity) FILTER (WHERE movement_type = 'SALIDA' AND movement_date > :since) AS del_window,
                           MAX(movement_date) FILTER (WHERE movement_type IN ('ENTRADA', 'SALIDA')) AS last_date,
                           MAX(movement_date) FILTER (WHERE movement_type = 'ENTRADA') AS last_receipt
                    FROM leather_movement
                    GROUP BY material_id
                ), last_cost AS (
                    -- movement_date e id van en el SELECT: H2 exige que el ORDER BY de DISTINCT ON esté en la lista.
                    SELECT DISTINCT ON (material_id) material_id, unit_cost, movement_date, id
                    FROM leather_movement
                    WHERE movement_type = 'ENTRADA' AND unit_cost IS NOT NULL
                    ORDER BY material_id, movement_date DESC, id DESC
                )
                SELECT li.material_id, m.name, m.sku, m.material_color_id, mc.name AS color_name,
                       COALESCE(m.is_primary_leather, FALSE) AS is_primary,
                       li.quantity_available, mv.rec, mv.rec_cost, mv.del, mv.n_rec, mv.n_del, mv.del_window,
                       mv.last_date, lc.unit_cost, li.avg_cost, li.avg_cost_updated_at, mv.last_receipt
                FROM leather_inventory li
                JOIN material m ON m.id = li.material_id
                LEFT JOIN material_color mc ON mc.id = m.material_color_id
                LEFT JOIN mv ON mv.material_id = li.material_id
                LEFT JOIN last_cost lc ON lc.material_id = li.material_id
                ORDER BY m.name, m.sku
                """, params, (rs, i) -> new Object[]{
                rs.getLong("material_id"), rs.getString("name"), rs.getString("sku"),
                rs.getObject("material_color_id", Long.class), rs.getString("color_name"),
                rs.getBoolean("is_primary"), nz(rs.getBigDecimal("quantity_available")),
                nz(rs.getBigDecimal("rec")), nz(rs.getBigDecimal("rec_cost")), nz(rs.getBigDecimal("del")),
                rs.getInt("n_rec"), rs.getInt("n_del"), nz(rs.getBigDecimal("del_window")),
                rs.getObject("last_date", LocalDate.class), rs.getBigDecimal("unit_cost"),
                rs.getBigDecimal("avg_cost"),
                rs.getTimestamp("avg_cost_updated_at") == null ? null
                        : rs.getTimestamp("avg_cost_updated_at").toLocalDateTime(),
                rs.getObject("last_receipt", LocalDate.class)});

        PendingByMaterial pending = pendingByMaterial();

        List<OverviewRow> rows = new ArrayList<>();
        BigDecimal stock = ZERO, rec = ZERO, recCost = ZERO, del = ZERO, pend = ZERO;
        BigDecimal stockValue = ZERO, recValue = ZERO, delValue = ZERO, pendValue = ZERO;
        int withStock = 0, outOfStock = 0, shortages = 0, nRec = 0, nDel = 0;
        for (Object[] r : base) {
            Long materialId = (Long) r[0];
            BigDecimal qty = (BigDecimal) r[6];
            BigDecimal rFt2 = (BigDecimal) r[7];
            BigDecimal dFt2 = (BigDecimal) r[9];
            BigDecimal window = (BigDecimal) r[12];
            BigDecimal pendFt2 = pending.ft2.getOrDefault(materialId, ZERO);
            BigDecimal shortage = pendFt2.subtract(qty.max(ZERO)).max(ZERO);
            BigDecimal avgDaily = window.signum() > 0
                    ? window.divide(BigDecimal.valueOf(COVERAGE_WINDOW_DAYS), 3, RoundingMode.HALF_UP) : ZERO;
            Integer coverage = avgDaily.signum() > 0 && qty.signum() > 0
                    ? qty.divide(avgDaily, 0, RoundingMode.DOWN).intValue() : null;
            int movements = (Integer) r[10] + (Integer) r[11];
            boolean cincho = ProductCostMath.isCinchoLeatherName((String) r[1]);
            BigDecimal list = price.forCincho(cincho);
            BigDecimal avg = (BigDecimal) r[15];
            BigDecimal stockPrice = avg != null && avg.signum() > 0 ? avg : list;
            BigDecimal rowStock = money(qty, stockPrice);
            rows.add(new OverviewRow(materialId, (String) r[1], (String) r[2], (Long) r[3], (String) r[4],
                    (Boolean) r[5], qty, rowStock, rFt2, dFt2, money(dFt2, list), pendFt2, shortage,
                    avgDaily, coverage, (BigDecimal) r[14], (LocalDate) r[13], movements, cincho, list,
                    avg, (java.time.LocalDateTime) r[16], (LocalDate) r[17]));
            stockValue = stockValue.add(rowStock);
            recValue = recValue.add(money(rFt2, list));
            delValue = delValue.add(money(dFt2, list));
            pendValue = pendValue.add(money(pendFt2, list));
            stock = stock.add(qty);
            rec = rec.add(rFt2);
            recCost = recCost.add((BigDecimal) r[8]);
            del = del.add(dFt2);
            pend = pend.add(pendFt2);
            nRec += (Integer) r[10];
            nDel += (Integer) r[11];
            if (qty.signum() > 0) withStock++; else outOfStock++;
            if (shortage.signum() > 0) shortages++;
        }
        // Lo que piden cueros sin fila de inventario también cuenta como pendiente.
        Map<Long, BigDecimal> withoutStock = new HashMap<>(pending.ft2);
        base.forEach(r -> withoutStock.remove((Long) r[0]));
        if (!withoutStock.isEmpty()) {
            Set<Long> cinchoIds = new HashSet<>(jdbc.queryForList(
                    "SELECT id FROM material WHERE id IN (:ids) AND UPPER(name) LIKE '%CINCHO%'",
                    new MapSqlParameterSource("ids", withoutStock.keySet()), Long.class));
            for (Map.Entry<Long, BigDecimal> e : withoutStock.entrySet()) {
                pend = pend.add(e.getValue());
                pendValue = pendValue.add(money(e.getValue(), price.forCincho(cinchoIds.contains(e.getKey()))));
            }
        }

        List<DailyPoint> daily = jdbc.query("""
                SELECT movement_date,
                       COALESCE(SUM(quantity) FILTER (WHERE movement_type = 'ENTRADA'), 0) AS rec,
                       COALESCE(SUM(quantity) FILTER (WHERE movement_type = 'SALIDA'), 0) AS del
                FROM leather_movement
                WHERE movement_date BETWEEN :from AND :to AND movement_type IN ('ENTRADA', 'SALIDA')
                GROUP BY movement_date
                ORDER BY movement_date
                """, params, (rs, i) -> new DailyPoint(rs.getObject("movement_date", LocalDate.class),
                rs.getBigDecimal("rec"), rs.getBigDecimal("del")));

        OverviewTotals totals = new OverviewTotals(stock, stockValue, rec, recValue, recCost,
                del, delValue, pend, pendValue, pending.tasks, pending.noRecipe,
                rows.size(), withStock, outOfStock, shortages, nRec, nDel);
        return new Overview(from, to, price, totals, rows, daily);
    }

    private record PendingByMaterial(Map<Long, BigDecimal> ft2, int tasks, int noRecipe) {
    }

    /** Pies² que piden los productos de tareas aún sin cuero (la cola de Materiales). */
    private PendingByMaterial pendingByMaterial() {
        Map<Long, BigDecimal> ft2 = new HashMap<>();
        int tasks = 0, noRecipe = 0;
        try {
            LeatherQueueTaskResponse.Queue queue = leatherRequisitionService.queue();
            for (LeatherQueueTaskResponse task : Optional.ofNullable(queue.getTasks()).orElse(List.of())) {
                boolean any = false;
                for (LeatherQueueTaskResponse.Item item : Optional.ofNullable(task.getItems()).orElse(List.of())) {
                    if ("SIN_RECETA".equals(item.getLeatherStatus())) noRecipe++;
                    if (!"PENDIENTE".equals(item.getLeatherStatus()) || item.getMaterialId() == null) continue;
                    ft2.merge(item.getMaterialId(), nz(item.getFt2Total()), BigDecimal::add);
                    any = true;
                }
                if (any) tasks++;
            }
        } catch (RuntimeException e) {
            log.warn("No se pudo calcular el cuero por entregar: {}", e.getMessage());
        }
        return new PendingByMaterial(ft2, tasks, noRecipe);
    }

    // ─── Movimientos ──────────────────────────────────────────────────────────

    private static final String MOVEMENT_FROM = """
            FROM leather_movement lm
            JOIN material m ON m.id = lm.material_id
            LEFT JOIN material_color mc ON mc.id = m.material_color_id
            LEFT JOIN supplier s ON s.id = lm.supplier_id
            LEFT JOIN production_order po ON po.id = lm.production_order_id
            LEFT JOIN leather_requisition lr ON lr.id = lm.requisition_id
            LEFT JOIN task_item ti ON ti.id = lm.task_item_id
            LEFT JOIN task t ON t.id = ti.task_id
            LEFT JOIN product p ON p.id = ti.product_id
            """;

    @Transactional(readOnly = true)
    public MovementPage movements(LocalDate from, LocalDate to, Long materialId, Long colorId, String type,
                                  String q, Integer page, Integer size) throws BusinessException {
        LocalDate[] range = range(from, to);
        int pg = page == null || page < 0 ? 0 : page;
        int sz = size == null || size <= 0 ? 50 : Math.min(size, MAX_PAGE_SIZE);
        Price price = price();

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("from", range[0]).addValue("to", range[1]);
        StringBuilder where = new StringBuilder(" WHERE lm.movement_date BETWEEN :from AND :to");
        if (materialId != null) {
            where.append(" AND lm.material_id = :materialId");
            params.addValue("materialId", materialId);
        }
        if (colorId != null) {
            where.append(" AND m.material_color_id = :colorId");
            params.addValue("colorId", colorId);
        }
        String t = type == null ? "" : type.trim().toUpperCase(Locale.ROOT);
        switch (t) {
            case "ENTRADA", "SALIDA", "ANULADO" -> {
                where.append(" AND lm.movement_type = :type");
                params.addValue("type", t);
            }
            case "VIGENTES" -> where.append(" AND lm.movement_type IN ('ENTRADA', 'SALIDA')");
            default -> { /* todos */ }
        }
        if (q != null && !q.isBlank()) {
            where.append("""
                     AND (lm.received_by ILIKE :q OR lm.delivered_by ILIKE :q OR po.code ILIKE :q
                          OR lr.code ILIKE :q OR t.code ILIKE :q OR lm.purchase_document ILIKE :q
                          OR s.name ILIKE :q OR lm.observations ILIKE :q OR p.code ILIKE :q OR p.name ILIKE :q
                          OR m.name ILIKE :q OR m.sku ILIKE :q)""");
            params.addValue("q", "%" + q.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }

        Object[] sum = jdbc.queryForObject("""
                SELECT COUNT(*) AS n,
                       COALESCE(SUM(lm.quantity) FILTER (WHERE lm.movement_type = 'ENTRADA'), 0) AS rec,
                       COALESCE(SUM(lm.quantity) FILTER (WHERE lm.movement_type = 'SALIDA'), 0) AS del,
                       COUNT(*) FILTER (WHERE lm.movement_type = 'ANULADO') AS cancelled,
                       COALESCE(SUM(lm.quantity) FILTER (WHERE lm.movement_type = 'ENTRADA'
                                                         AND UPPER(m.name) LIKE '%CINCHO%'), 0) AS rec_cincho,
                       COALESCE(SUM(lm.quantity) FILTER (WHERE lm.movement_type = 'SALIDA'
                                                         AND UPPER(m.name) LIKE '%CINCHO%'), 0) AS del_cincho
                """ + MOVEMENT_FROM + where, params, (rs, i) -> new Object[]{
                rs.getLong("n"), rs.getBigDecimal("rec"), rs.getBigDecimal("del"), rs.getInt("cancelled"),
                rs.getBigDecimal("rec_cincho"), rs.getBigDecimal("del_cincho")});
        long total = (Long) sum[0];
        MovementSummary summary = new MovementSummary((int) total,
                (BigDecimal) sum[1], splitMoney((BigDecimal) sum[1], (BigDecimal) sum[4], price),
                (BigDecimal) sum[2], splitMoney((BigDecimal) sum[2], (BigDecimal) sum[5], price), (Integer) sum[3]);

        params.addValue("limit", sz).addValue("offset", (long) pg * sz);
        List<Movement> items = jdbc.query("""
                SELECT lm.id, lm.movement_type, lm.material_id, m.name AS material_name, m.sku AS material_sku,
                       mc.name AS color_name, lm.quantity, lm.unit_cost, lm.total_cost, lm.movement_date,
                       lm.supplier_id, s.name AS supplier_name, lm.purchase_document,
                       lm.production_order_id, po.code AS po_code, po.order_type,
                       lm.requisition_id, lr.code AS requisition_code, t.code AS task_code,
                       p.code AS product_code, p.name AS product_name,
                       lm.delivered_by, lm.received_by, lm.observations, lm.balance_after, lm.created_at
                """ + MOVEMENT_FROM + where + """
                 ORDER BY lm.movement_date DESC, lm.created_at DESC NULLS LAST, lm.id DESC
                 LIMIT :limit OFFSET :offset
                """, params, (rs, i) -> movement(rs, price));
        return new MovementPage(items, pg, sz, total, summary, price);
    }

    private static Movement movement(ResultSet rs, Price price) throws SQLException {
        BigDecimal qty = nz(rs.getBigDecimal("quantity"));
        Timestamp created = rs.getTimestamp("created_at");
        return new Movement(rs.getLong("id"), rs.getString("movement_type"), rs.getLong("material_id"),
                rs.getString("material_name"), rs.getString("material_sku"), rs.getString("color_name"),
                qty, rs.getBigDecimal("unit_cost"), rs.getBigDecimal("total_cost"),
                money(qty, priceFor(price, rs.getString("material_name"))),
                rs.getObject("movement_date", LocalDate.class),
                rs.getObject("supplier_id", Long.class), rs.getString("supplier_name"), rs.getString("purchase_document"),
                rs.getObject("production_order_id", Long.class), rs.getString("po_code"), rs.getString("order_type"),
                rs.getObject("requisition_id", Long.class), rs.getString("requisition_code"), rs.getString("task_code"),
                rs.getString("product_code"), rs.getString("product_name"),
                rs.getString("delivered_by"), rs.getString("received_by"), rs.getString("observations"),
                rs.getBigDecimal("balance_after"), created == null ? null : created.toLocalDateTime());
    }

    // ─── Kardex ───────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Kardex kardex(Long materialId, LocalDate from, LocalDate to) throws BusinessException {
        if (materialId == null) throw new BusinessException("Seleccione un cuero para ver su kardex.");
        LocalDate[] range = range(from, to);
        from = range[0];
        to = range[1];
        Price price = price();
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("materialId", materialId).addValue("from", from).addValue("to", to);

        List<Object[]> head = jdbc.query("""
                SELECT m.name, m.sku, mc.name AS color_name, COALESCE(li.quantity_available, 0) AS stock,
                       li.avg_cost,
                       COALESCE((SELECT SUM(CASE WHEN movement_type = 'ENTRADA' THEN quantity ELSE -quantity END)
                                 FROM leather_movement
                                 WHERE material_id = :materialId AND movement_date > :to
                                   AND movement_type IN ('ENTRADA', 'SALIDA')), 0) AS net_after
                FROM material m
                LEFT JOIN material_color mc ON mc.id = m.material_color_id
                LEFT JOIN leather_inventory li ON li.material_id = m.id
                WHERE m.id = :materialId
                """, params, (rs, i) -> new Object[]{rs.getString("name"), rs.getString("sku"),
                rs.getString("color_name"), rs.getBigDecimal("stock"), rs.getBigDecimal("avg_cost"),
                rs.getBigDecimal("net_after")});
        if (head.isEmpty()) throw new BusinessException("No existe el cuero " + materialId + ".");
        Object[] h = head.get(0);
        BigDecimal list = priceFor(price, (String) h[0]);
        BigDecimal avg = (BigDecimal) h[4];
        BigDecimal p = avg != null && avg.signum() > 0 ? avg : list;
        BigDecimal stock = (BigDecimal) h[3];
        BigDecimal closing = stock.subtract((BigDecimal) h[5]);

        List<Movement> movs = jdbc.query("""
                SELECT lm.id, lm.movement_type, lm.material_id, m.name AS material_name, m.sku AS material_sku,
                       mc.name AS color_name, lm.quantity, lm.unit_cost, lm.total_cost, lm.movement_date,
                       lm.supplier_id, s.name AS supplier_name, lm.purchase_document,
                       lm.production_order_id, po.code AS po_code, po.order_type,
                       lm.requisition_id, lr.code AS requisition_code, t.code AS task_code,
                       p.code AS product_code, p.name AS product_name,
                       lm.delivered_by, lm.received_by, lm.observations, lm.balance_after, lm.created_at
                """ + MOVEMENT_FROM + """
                 WHERE lm.material_id = :materialId AND lm.movement_date BETWEEN :from AND :to
                 ORDER BY lm.movement_date, lm.created_at NULLS FIRST, lm.id
                """, params, (rs, i) -> movement(rs, price));

        BigDecimal in = ZERO, out = ZERO;
        for (Movement m : movs) {
            if ("ENTRADA".equals(m.movementType())) in = in.add(m.quantity());
            else if ("SALIDA".equals(m.movementType())) out = out.add(m.quantity());
        }
        BigDecimal opening = closing.subtract(in).add(out);

        List<KardexRow> rows = new ArrayList<>();
        BigDecimal balance = opening;
        for (Movement m : movs) {
            BigDecimal inQ = null, outQ = null;
            boolean cancelled = "ANULADO".equals(m.movementType());
            if ("ENTRADA".equals(m.movementType())) {
                inQ = m.quantity();
                balance = balance.add(inQ);
            } else if ("SALIDA".equals(m.movementType())) {
                outQ = m.quantity();
                balance = balance.subtract(outQ);
            }
            rows.add(new KardexRow(m.id(), m.movementDate(), m.movementType(), reference(m), detail(m),
                    inQ, outQ, balance, inQ == null ? null : money(inQ, p), outQ == null ? null : money(outQ, p),
                    money(balance, p), m.unitCost(), m.deliveredBy(), m.receivedBy(), cancelled));
        }
        return new Kardex(materialId, (String) h[0], (String) h[1], (String) h[2], from, to, price,
                opening, money(opening, p), in, out, closing, money(closing, p), stock, rows);
    }

    private static String reference(Movement m) {
        if ("ENTRADA".equals(m.movementType())) {
            if (m.supplierName() != null) return m.supplierName();
            return m.purchaseDocument() != null ? "Doc. " + m.purchaseDocument() : "Recepción";
        }
        if ("SALIDA".equals(m.movementType())) {
            if (m.requisitionCode() != null) return m.requisitionCode();
            if (m.productionOrderCode() != null) return m.productionOrderCode();
            return "Entrega sin OP";
        }
        return "Anulado";
    }

    private static String detail(Movement m) {
        List<String> parts = new ArrayList<>();
        if ("ENTRADA".equals(m.movementType()) && m.purchaseDocument() != null && m.supplierName() != null) {
            parts.add("Doc. " + m.purchaseDocument());
        }
        if (m.requisitionCode() != null && m.productionOrderCode() != null) parts.add(m.productionOrderCode());
        if (m.taskCode() != null) parts.add(m.taskCode());
        if (m.productName() != null) parts.add(m.productName());
        return parts.isEmpty() ? null : String.join(" · ", parts);
    }

    // ─── Órdenes que esperan cuero ────────────────────────────────────────────

    /**
     * OPs pendientes o en proceso con tareas aún sin cuero y sin entrega desde el kardex: lo que antes
     * se armaba en el navegador bajando todas las órdenes y todas las tareas.
     */
    @Transactional(readOnly = true)
    public List<DeliveryOrder> deliveryOrders() {
        List<Object[]> orders = jdbc.query("""
                SELECT po.id, po.code, po.order_type, po.status, po.customer_name, po.seller_name, po.start_date,
                       po.created_at, po.delivery_date, tk.pending, tk.total
                FROM production_order po
                JOIN (SELECT production_order_id,
                             COUNT(*) FILTER (WHERE COALESCE(leather_delivered, FALSE) = FALSE) AS pending,
                             COUNT(*) AS total
                      FROM task
                      WHERE status <> 'CANCELLED' AND production_order_id IS NOT NULL
                      GROUP BY production_order_id) tk ON tk.production_order_id = po.id
                WHERE po.status IN ('PENDING', 'IN_PROGRESS') AND tk.pending > 0
                  AND NOT EXISTS (SELECT 1 FROM leather_movement lm
                                  WHERE lm.production_order_id = po.id AND lm.movement_type = 'SALIDA')
                ORDER BY COALESCE(po.start_date, po.created_at::date), po.id
                """, new MapSqlParameterSource(), (rs, i) -> {
            Timestamp created = rs.getTimestamp("created_at");
            return new Object[]{rs.getLong("id"), rs.getString("code"), rs.getString("order_type"),
                    rs.getString("status"), rs.getString("customer_name"), rs.getString("seller_name"),
                    rs.getObject("start_date", LocalDate.class), created == null ? null : created.toLocalDateTime(),
                    rs.getObject("delivery_date", LocalDate.class), rs.getInt("pending"), rs.getInt("total")};
        });
        if (orders.isEmpty()) return List.of();

        List<Long> ids = orders.stream().map(o -> (Long) o[0]).toList();
        Map<Long, List<DeliveryOrderItem>> items = new HashMap<>();
        jdbc.query("""
                SELECT poi.id, poi.production_order_id, poi.product_id, p.code, p.name, c.name AS color_name,
                       poi.quantity, p.leather_consumption, poi.observations
                FROM production_order_item poi
                LEFT JOIN product p ON p.id = poi.product_id
                LEFT JOIN colors c ON c.id = poi.color_id
                WHERE poi.production_order_id IN (:ids)
                ORDER BY poi.production_order_id, poi.id
                """, new MapSqlParameterSource("ids", ids), rs -> {
            BigDecimal cons = rs.getBigDecimal("leather_consumption");
            Integer qty = rs.getObject("quantity", Integer.class);
            BigDecimal total = cons != null && qty != null ? cons.multiply(BigDecimal.valueOf(qty)) : null;
            items.computeIfAbsent(rs.getLong("production_order_id"), k -> new ArrayList<>())
                    .add(new DeliveryOrderItem(rs.getLong("id"), rs.getObject("product_id", Long.class),
                            rs.getString("code"), rs.getString("name"), rs.getString("color_name"), qty, cons,
                            total, rs.getString("observations")));
        });

        List<DeliveryOrder> out = new ArrayList<>();
        for (Object[] o : orders) {
            out.add(new DeliveryOrder((Long) o[0], (String) o[1], (String) o[2], (String) o[3], (String) o[4],
                    (String) o[5], (LocalDate) o[6], (java.time.LocalDateTime) o[7], (LocalDate) o[8],
                    (Integer) o[9], (Integer) o[10], items.getOrDefault((Long) o[0], List.of())));
        }
        return out;
    }

    // ─── Utilidades ───────────────────────────────────────────────────────────

    /** Rango por defecto: del 1 del mes a hoy. Máximo 3 años para no barrer toda la tabla por error. */
    static LocalDate[] range(LocalDate from, LocalDate to) throws BusinessException {
        LocalDate t = to != null ? to : LocalDate.now();
        LocalDate f = from != null ? from : t.withDayOfMonth(1);
        if (f.isAfter(t)) throw new BusinessException("La fecha inicial no puede ser mayor que la final.");
        if (ChronoUnit.DAYS.between(f, t) > 366L * 3) {
            throw new BusinessException("El rango máximo es de 3 años.");
        }
        return new LocalDate[]{f, t};
    }

    /** Valor de un total de pies² del que {@code cinchoFt2} es cuero de cincho. */
    static BigDecimal splitMoney(BigDecimal totalFt2, BigDecimal cinchoFt2, Price price) {
        return money(nz(totalFt2).subtract(nz(cinchoFt2)), price.pricePerSqft())
                .add(money(nz(cinchoFt2), price.cinchoPricePerSqft()));
    }

    static BigDecimal money(BigDecimal ft2, BigDecimal price) {
        if (ft2 == null || price == null) return ZERO;
        return ft2.multiply(price).setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? ZERO : v;
    }

    private static BigDecimal toBig(Object v) {
        if (v == null) return null;
        if (v instanceof BigDecimal b) return b;
        if (v instanceof Number n) return new BigDecimal(n.toString());
        try {
            return new BigDecimal(v.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
