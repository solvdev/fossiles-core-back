package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.response.OrderHistoryResponse;
import com.fossiles.fossilescorebackend.application.dto.response.OrderHistoryResponse.Event;
import com.fossiles.fossilescorebackend.application.dto.response.OrderHistoryResponse.Step;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskEventEntity;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Arma el historial de una orden con lo que el sistema ya guarda: la bitácora de actividad
 * (quién llamó qué y, desde este cambio, si se rechazó y por qué), los eventos de las tareas y
 * los ingresos a bodega. No escribe nada.
 *
 * <p>Horas: la bitácora, los eventos de tarea, el kardex y la venta en línea están en hora de
 * Guatemala; la orden y la tarea guardan {@code created_at} con la hora del servidor, y por eso
 * esas dos se convierten.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderHistoryService {

    private static final ZoneId GUATEMALA = ZoneId.of("America/Guatemala");
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d/MM HH:mm");
    private static final Set<String> SALE_DONE = Set.of("ENVIADO", "ENTREGADO");
    private static final Set<String> SALE_CANCELLED = Set.of("ANULADO", "ANULADA", "CANCELADO", "DEVOLUCION");
    private static final Set<String> TASK_PRODUCED = Set.of("COMPLETED", "AWAITING_WAREHOUSE");
    private static final Set<String> TASK_OPEN = Set.of("PENDING", "IN_PROGRESS", "PAUSED");
    /** Sin movimiento por más de estas horas, una tarea pendiente cuenta como detenida. */
    private static final long STALE_HOURS = 24;
    private static final int MERGE_MINUTES = 10;

    private static final Pattern TASK_PATH = Pattern.compile("^/api/tasks/(\\d+)(/.*)?$");
    private static final Pattern ITEM_IN_PATH = Pattern.compile("/item/(\\d+)(/|$)");
    private static final Pattern DISPATCH_SALE = Pattern.compile("/(?:dispatch|dispatch-customer)/(\\d+)$");

    private final NamedParameterJdbcTemplate jdbc;

    // ==================== API ====================

    @Transactional(readOnly = true)
    public OrderHistoryResponse forProductionOrder(Long productionOrderId) throws ResourceNotFoundException {
        return build(productionOrderId, null);
    }

    @Transactional(readOnly = true)
    public OrderHistoryResponse forOnlineSale(Long onlineSaleId) throws ResourceNotFoundException {
        return build(null, onlineSaleId);
    }

    /**
     * Para el dashboard: ventas en línea sin enviar y órdenes con intentos rechazados en los
     * últimos {@code days} días, primero las detenidas. Sin la línea de tiempo.
     */
    @Transactional(readOnly = true)
    public List<OrderHistoryResponse> attentionList(int days) {
        int window = Math.max(1, Math.min(days, 30));
        List<OrderHistoryResponse> out = new ArrayList<>();
        Set<Long> seenOrders = new LinkedHashSet<>();

        List<Long> saleIds = jdbc.queryForList(
                "SELECT id FROM online_sale WHERE status IN ('EN_PRODUCCION', 'PRODUCIDO') ORDER BY id",
                new MapSqlParameterSource(), Long.class);
        // Cada historial son varias consultas cortas: de a cuatro a la vez la lista sale en un par de segundos.
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<OrderHistoryResponse>> pending = new ArrayList<>();
            for (Long saleId : saleIds) {
                pending.add(pool.submit(() -> build(null, saleId)));
            }
            for (Future<OrderHistoryResponse> future : pending) {
                try {
                    OrderHistoryResponse history = future.get();
                    out.add(withoutEvents(history));
                    if (history.productionOrderId() != null) {
                        seenOrders.add(history.productionOrderId());
                    }
                } catch (ExecutionException e) {
                    // La venta se borró entre una consulta y otra, o su historial falló: no tumba la lista.
                    if (!(e.getCause() instanceof ResourceNotFoundException)) {
                        log.warn("No se pudo armar el historial de una venta: {}", e.getCause().toString());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            pool.shutdownNow();
        }

        // Órdenes que no son de venta en línea donde el sistema rechazó algo hace poco.
        List<String> rejectedPaths = jdbc.queryForList("""
                SELECT DISTINCT request_path FROM user_activity_log
                WHERE created_at >= :from AND status_code >= 400 AND http_method <> 'GET'
                  AND request_path ~ '^/api/production-orders/[0-9]+(/|$)'
                """, new MapSqlParameterSource("from", Timestamp.valueOf(GuatemalaDateTime.now().minusDays(window))),
                String.class);
        Pattern orderInPath = Pattern.compile("^/api/production-orders/(\\d+)");
        for (String path : rejectedPaths) {
            Matcher m = orderInPath.matcher(path);
            if (!m.find()) {
                continue;
            }
            Long orderId = Long.valueOf(m.group(1));
            if (!seenOrders.add(orderId)) {
                continue;
            }
            try {
                OrderHistoryResponse history = build(orderId, null);
                if (!"DONE".equals(history.status()) && !"CANCELLED".equals(history.status())) {
                    out.add(withoutEvents(history));
                }
            } catch (ResourceNotFoundException ignored) {
                // Orden borrada después del rechazo.
            }
        }

        out.sort(Comparator
                .comparing((OrderHistoryResponse h) -> "STUCK".equals(h.status()) ? 0 : 1)
                .thenComparing(OrderHistoryResponse::since, Comparator.nullsLast(Comparator.naturalOrder())));
        return out;
    }

    private static OrderHistoryResponse withoutEvents(OrderHistoryResponse h) {
        return new OrderHistoryResponse(h.productionOrderId(), h.orderCode(), h.orderType(), h.onlineSaleId(),
                h.saleNumber(), h.customerName(), h.productSummary(), h.status(), h.headline(), h.detail(),
                h.since(), h.rejectedCount(), h.steps(), List.of());
    }

    // ==================== armado ====================

    private record Raw(LocalDateTime at, String userName, String area, String title, String detail,
                       String outcome, String reason, Long taskId) {
    }

    private OrderHistoryResponse build(Long requestedOrderId, Long requestedSaleId) throws ResourceNotFoundException {
        Map<String, Object> sale = null;
        Long saleId = requestedSaleId;
        Long orderId = requestedOrderId;

        if (saleId != null) {
            sale = one("SELECT * FROM online_sale WHERE id = :id", Map.of("id", saleId));
            if (sale == null) {
                throw new ResourceNotFoundException("OnlineSale", saleId);
            }
        }

        List<Map<String, Object>> items;
        String itemSql = """
                SELECT poi.id, poi.production_order_id, poi.quantity, poi.warehouse_received_qty,
                       poi.online_sale_id, p.code AS product_code, p.name AS product_name, c.name AS color_name
                FROM production_order_item poi
                LEFT JOIN product p ON p.id = poi.product_id
                LEFT JOIN colors c ON c.id = poi.color_id
                """;
        if (saleId != null) {
            items = jdbc.queryForList(itemSql + " WHERE poi.online_sale_id = :sale ORDER BY poi.id",
                    Map.of("sale", saleId));
            if (orderId == null && !items.isEmpty()) {
                orderId = asLong(items.get(0).get("production_order_id"));
            }
        } else {
            items = jdbc.queryForList(itemSql + " WHERE poi.production_order_id = :po ORDER BY poi.id",
                    Map.of("po", orderId));
        }

        Map<String, Object> order = null;
        if (orderId != null) {
            order = one("SELECT * FROM production_order WHERE id = :id", Map.of("id", orderId));
            if (order == null && saleId == null) {
                throw new ResourceNotFoundException("ProductionOrder", orderId);
            }
        }
        final Long finalOrderId = order != null ? orderId : null;
        if (finalOrderId != null) {
            items = items.stream()
                    .filter(i -> Objects.equals(asLong(i.get("production_order_id")), finalOrderId))
                    .collect(Collectors.toList());
        }

        // Abierta desde la orden: si toda es de una sola venta en línea, se muestra esa venta.
        if (sale == null && !items.isEmpty()) {
            Set<Long> saleIds = items.stream().map(i -> asLong(i.get("online_sale_id")))
                    .filter(Objects::nonNull).collect(Collectors.toSet());
            if (saleIds.size() == 1) {
                saleId = saleIds.iterator().next();
                sale = one("SELECT * FROM online_sale WHERE id = :id", Map.of("id", saleId));
            }
        }
        final Long finalSaleId = sale != null ? saleId : null;
        final boolean scopedToSale = requestedSaleId != null;

        List<Long> itemIds = items.stream().map(i -> asLong(i.get("id"))).collect(Collectors.toList());
        List<Map<String, Object>> taskItems = itemIds.isEmpty() ? List.of() : jdbc.queryForList("""
                SELECT id, task_id, production_order_item_id, leather_delivered, materials_delivered, die_cut_ready
                FROM task_item WHERE production_order_item_id IN (:items)
                """, Map.of("items", itemIds));
        Set<Long> taskItemIds = taskItems.stream().map(t -> asLong(t.get("id"))).collect(Collectors.toSet());
        Set<Long> taskIds = taskItems.stream().map(t -> asLong(t.get("task_id")))
                .filter(Objects::nonNull).collect(Collectors.toCollection(LinkedHashSet::new));
        List<Map<String, Object>> tasks = taskIds.isEmpty() ? List.of() : jdbc.queryForList(
                "SELECT id, code, status, desk, created_at, started_at, completed_at FROM task WHERE id IN (:ids) ORDER BY id",
                Map.of("ids", taskIds));
        Map<Long, String> taskCodes = new LinkedHashMap<>();
        tasks.forEach(t -> taskCodes.put(asLong(t.get("id")), str(t.get("code"))));

        LocalDateTime saleCreated = sale != null ? time(sale.get("created_at")) : null;
        LocalDateTime orderCreated = order != null ? serverToGuatemala(time(order.get("created_at"))) : null;
        LocalDateTime from = earliest(saleCreated, orderCreated);
        if (from == null) {
            from = GuatemalaDateTime.now().minusDays(30);
        }
        from = from.minusHours(1);

        // Tareas por las que pasó la pieza y ya no existen: se reconocen por el id de la pieza en la ruta.
        Set<Long> allTaskIds = new LinkedHashSet<>(taskIds);
        if (!taskItemIds.isEmpty()) {
            List<String> paths = jdbc.queryForList("""
                    SELECT DISTINCT request_path FROM user_activity_log
                    WHERE created_at >= :from AND http_method <> 'GET' AND request_path ~ :rx
                    """, new MapSqlParameterSource("from", Timestamp.valueOf(from))
                            .addValue("rx", "^/api/tasks/[0-9]+/.*/item/(" + join(taskItemIds) + ")(/|$)"),
                    String.class);
            for (String path : paths) {
                Matcher m = TASK_PATH.matcher(path);
                if (m.matches()) {
                    allTaskIds.add(Long.valueOf(m.group(1)));
                }
            }
        }

        List<Raw> raws = new ArrayList<>();

        if (sale != null) {
            raws.add(new Raw(saleCreated, userName(asLong(sale.get("created_by"))), "VENTAS",
                    "Registró la venta #" + saleLabel(sale), null, "OK", null, null));
        }
        if (order != null) {
            raws.add(new Raw(orderCreated, userName(asLong(order.get("created_by"))),
                    sale != null ? "VENTAS" : "PRODUCCION",
                    "Generó la orden " + str(order.get("code")), null, "OK", null, null));
        }

        // Orden parada o reanudada (lo que se quitó o regresó a cada línea, con su motivo).
        if (order != null) {
            for (Map<String, Object> s : stopMovements(asLong(order.get("id")))) {
                boolean stop = "STOP".equals(str(s.get("kind")));
                raws.add(new Raw(time(s.get("created_at")), fullName(s), "PRODUCCION",
                        (stop ? "Paró " : "Reanudó ") + s.get("total_units") + " piezas de la orden",
                        str(s.get("detail")), "OK", str(s.get("reason")), null));
            }
        }

        // Eventos de las tareas (inicio, pausa, término, piezas que llegaron).
        List<Map<String, Object>> taskEvents = allTaskIds.isEmpty() ? List.of() : jdbc.queryForList("""
                SELECT e.task_id, e.event_type, e.reason, e.detail, e.created_at,
                       u.first_name, u.last_name, u.username
                FROM task_event e LEFT JOIN users u ON u.id = e.created_by
                WHERE e.task_id IN (:ids) AND e.created_at >= :from
                ORDER BY e.created_at, e.id
                """, new MapSqlParameterSource("ids", allTaskIds).addValue("from", Timestamp.valueOf(from)));
        for (Map<String, Object> e : taskEvents) {
            Long taskId = asLong(e.get("task_id"));
            String type = str(e.get("event_type"));
            String detail = str(e.get("detail"));
            if (TaskEventEntity.ITEM_MOVED.equals(type) && !mentionsAny(detail, items)) {
                continue;
            }
            raws.add(new Raw(time(e.get("created_at")), fullName(e), "PRODUCCION",
                    taskEventTitle(type, taskLabel(taskId, taskCodes, tasks)),
                    detail, "OK", str(e.get("reason")), taskId));
        }

        // Piezas movidas de tarea antes de que existiera el evento: la tarea nueva nace en el mismo
        // segundo que la llamada a mover, y así se sabe quién la movió.
        Set<Long> movedByEvent = taskEvents.stream()
                .filter(e -> TaskEventEntity.ITEM_MOVED.equals(str(e.get("event_type"))))
                .map(e -> asLong(e.get("task_id"))).collect(Collectors.toSet());
        List<Map<String, Object>> legacyMoves = tasks.stream().allMatch(t -> movedByEvent.contains(asLong(t.get("id"))))
                ? List.of()
                : jdbc.queryForList("""
                        SELECT l.created_at, u.first_name, u.last_name, u.username
                        FROM user_activity_log l LEFT JOIN users u ON u.id = l.user_id
                        WHERE l.created_at >= :from AND l.request_path = '/api/tasks/move-item'
                          AND (l.status_code IS NULL OR l.status_code < 400)
                        """, new MapSqlParameterSource("from", Timestamp.valueOf(from)));
        for (Map<String, Object> task : tasks) {
            Long taskId = asLong(task.get("id"));
            LocalDateTime created = serverToGuatemala(time(task.get("created_at")));
            if (movedByEvent.contains(taskId) || created == null) {
                continue;
            }
            for (Map<String, Object> move : legacyMoves) {
                LocalDateTime at = time(move.get("created_at"));
                if (Math.abs(Duration.between(created, at).getSeconds()) <= 5) {
                    raws.add(new Raw(at, fullName(move), "PRODUCCION",
                            "Movió la pieza a " + taskLabel(taskId, taskCodes, tasks), null, "OK", null, taskId));
                    break;
                }
            }
        }

        // Ingresos a Bodega PT de las piezas de esta orden: confirman que un escaneo sí recibió.
        List<LocalDateTime> receiptTimes = order == null ? List.of() : jdbc.queryForList("""
                SELECT created_at FROM product_inventory_kardex
                WHERE reference_type = 'PRODUCTION_ORDER_WH_UNIT' AND reference_number LIKE :prefix
                """, Map.of("prefix", str(order.get("code")) + "-WH-UNIT-%"), Timestamp.class)
                .stream().map(Timestamp::toLocalDateTime).collect(Collectors.toList());
        LocalDateTime dispatchedAt = sale != null ? time(sale.get("dispatched_at")) : null;

        // Bitácora de actividad.
        List<String> alternatives = new ArrayList<>();
        if (finalOrderId != null) {
            alternatives.add("production-orders/" + finalOrderId + "(/|$)");
            alternatives.add("public/online-warehouse/orders/" + finalOrderId + "(/|$)");
        }
        if (finalSaleId != null) {
            alternatives.add("online-sales/" + finalSaleId + "(/|$)");
            alternatives.add("public/online-warehouse/sales/" + finalSaleId + "(/|$)");
        }
        if (!allTaskIds.isEmpty()) {
            alternatives.add("tasks/(" + join(allTaskIds) + ")(/|$)");
        }
        List<Map<String, Object>> logs = alternatives.isEmpty() ? List.of() : jdbc.queryForList("""
                SELECT l.created_at, l.http_method, l.request_path, l.status_code, l.error_message,
                       u.first_name, u.last_name, u.username
                FROM user_activity_log l LEFT JOIN users u ON u.id = l.user_id
                WHERE l.created_at >= :from AND l.http_method <> 'GET' AND l.request_path ~ :rx
                ORDER BY l.created_at, l.id
                """, new MapSqlParameterSource("from", Timestamp.valueOf(from))
                .addValue("rx", "^/api/(" + String.join("|", alternatives) + ")"));

        for (Map<String, Object> log : logs) {
            String path = str(log.get("request_path"));
            String method = str(log.get("http_method"));
            LocalDateTime at = time(log.get("created_at"));
            Integer status = log.get("status_code") != null ? ((Number) log.get("status_code")).intValue() : null;
            String error = str(log.get("error_message"));
            String who = fullName(log);

            Matcher item = ITEM_IN_PATH.matcher(path);
            if (item.find() && !taskItemIds.contains(Long.valueOf(item.group(1)))) {
                continue; // misma tarea, pieza de otra orden
            }
            Matcher dispatchSale = DISPATCH_SALE.matcher(path);
            if (dispatchSale.find() && scopedToSale && !Long.valueOf(dispatchSale.group(1)).equals(finalSaleId)) {
                continue; // misma orden, otra venta
            }

            // Antes de este historial no se guardaba el resultado: se da por hecho, salvo recibir y
            // enviar, que se confirman más abajo contra el ingreso a bodega y la fecha de despacho.
            String outcome = status != null && status >= 400 ? "REJECTED" : "OK";
            Long taskId = null;
            Matcher taskPath = TASK_PATH.matcher(path);
            if (taskPath.matches()) {
                taskId = Long.valueOf(taskPath.group(1));
            }
            String label = taskId != null ? taskLabel(taskId, taskCodes, tasks) : null;

            String area;
            String done;
            String attempt;
            String detail = null;

            if (path.endsWith("/receive-warehouse")) {
                area = "BODEGA";
                done = "Recibió en bodega";
                attempt = "Intentó recibir en bodega";
                if (status == null) {
                    outcome = near(receiptTimes, at) ? "OK" : "UNKNOWN";
                    if ("UNKNOWN".equals(outcome)) {
                        done = "Escaneó para recibir en bodega";
                    }
                }
            } else if (dispatchSale.reset().find()) {
                area = "BODEGA";
                done = "Envió el pedido";
                attempt = "Intentó enviar";
                if (status == null) {
                    outcome = dispatchedAt != null && Math.abs(Duration.between(at, dispatchedAt).getSeconds()) <= 60
                            ? "OK" : "REJECTED";
                }
            } else if (path.endsWith("/scan")) {
                area = "BODEGA";
                done = "Escaneó la venta en la app";
                attempt = "Intentó escanear la venta";
            } else if (taskId != null) {
                String tail = taskPath.group(2) == null ? "" : taskPath.group(2);
                if (tail.startsWith("/status") || tail.startsWith("/pause") || tail.startsWith("/resume")) {
                    if (!"REJECTED".equals(outcome) && hasTaskEventNear(taskEvents, taskId, at)) {
                        continue; // ya está como evento de la tarea, con su tipo
                    }
                    area = "PRODUCCION";
                    done = "Cambió el estado de " + label;
                    attempt = "Intentó cambiar el estado de " + label;
                } else if (tail.startsWith("/leather-delivery")) {
                    area = "PRODUCCION";
                    done = "DELETE".equals(method) ? "Quitó la entrega de cuero" : "Entregó el cuero";
                    attempt = "Intentó entregar el cuero";
                } else if (tail.startsWith("/die-cut") && tail.endsWith("/planned-date")) {
                    area = "PRODUCCION";
                    done = "Programó el troquel";
                    attempt = "Intentó programar el troquel";
                } else if (tail.startsWith("/die-cut")) {
                    area = "PRODUCCION";
                    done = "DELETE".equals(method) ? "Quitó la marca de troquel" : "Marcó el troquel listo";
                    attempt = "Intentó marcar el troquel";
                } else if (tail.startsWith("/materials-pick")) {
                    area = "MATERIALES";
                    done = "Surtió materiales";
                    attempt = "Intentó surtir materiales";
                } else if (tail.startsWith("/materials-delivery")) {
                    area = "MATERIALES";
                    done = "DELETE".equals(method) ? "Quitó la entrega de materiales" : "Entregó los materiales";
                    attempt = "Intentó entregar los materiales";
                } else {
                    area = "PRODUCCION";
                    done = "Actualizó " + label;
                    attempt = "Intentó actualizar " + label;
                }
            } else if (path.contains("/online-sales/")) {
                area = "VENTAS";
                if (path.endsWith("/shipment")) {
                    done = "Registró el envío";
                    attempt = "Intentó registrar el envío";
                    detail = shipmentDetail(sale);
                } else if (path.contains("cancel-dispatch")) {
                    done = "Canceló el despacho";
                    attempt = "Intentó cancelar el despacho";
                } else if ("DELETE".equals(method)) {
                    done = "Eliminó la venta";
                    attempt = "Intentó eliminar la venta";
                } else if (path.matches(".*/online-sales/\\d+$")) {
                    done = "Editó la venta";
                    attempt = "Intentó editar la venta";
                } else {
                    done = "Actualizó la venta";
                    attempt = "Intentó actualizar la venta";
                }
            } else {
                area = "PRODUCCION";
                if (path.matches(".*/production-orders/\\d+/stop(/resume)?$")) {
                    if (!"REJECTED".equals(outcome)) {
                        continue; // ya está como movimiento de parar o reanudar, con su detalle
                    }
                    done = "Paró piezas de la orden";
                    attempt = path.endsWith("/resume") ? "Intentó reanudar piezas de la orden"
                            : "Intentó parar piezas de la orden";
                } else if ("DELETE".equals(method)) {
                    done = "Eliminó en la orden";
                    attempt = "Intentó eliminar en la orden";
                } else if (path.matches(".*/production-orders/\\d+$")) {
                    done = "Editó la orden";
                    attempt = "Intentó editar la orden";
                } else {
                    done = "Actualizó la orden";
                    attempt = "Intentó actualizar la orden";
                }
            }

            boolean rejected = "REJECTED".equals(outcome);
            String reason = rejected
                    ? (error != null ? error : status == null
                            ? "El pedido no quedó enviado. El motivo no se guardaba antes de este historial." : null)
                    : null;
            raws.add(new Raw(at, who, area, rejected ? attempt : done, detail, outcome, reason, taskId));
        }

        raws.sort(Comparator.comparing(Raw::at, Comparator.nullsFirst(Comparator.naturalOrder())));
        List<Event> events = merge(raws);
        int rejectedCount = (int) raws.stream().filter(r -> "REJECTED".equals(r.outcome())).count();

        return summarize(order, sale, items, taskItems, tasks, raws, events, rejectedCount, finalOrderId, finalSaleId);
    }

    // ==================== resumen ====================

    private OrderHistoryResponse summarize(Map<String, Object> order, Map<String, Object> sale,
                                           List<Map<String, Object>> items, List<Map<String, Object>> taskItems,
                                           List<Map<String, Object>> tasks, List<Raw> raws, List<Event> events,
                                           int rejectedCount, Long orderId, Long saleId) {
        String saleStatus = sale != null ? str(sale.get("status")) : null;
        String orderStatus = order != null ? str(order.get("status")) : null;
        boolean done = sale != null ? SALE_DONE.contains(saleStatus) : "COMPLETED".equals(orderStatus);
        boolean cancelled = sale != null ? SALE_CANCELLED.contains(saleStatus) : "CANCELLED".equals(orderStatus);

        boolean hasTasks = !tasks.isEmpty();
        boolean suppliesReady = !taskItems.isEmpty() && taskItems.stream().allMatch(t ->
                Boolean.TRUE.equals(t.get("leather_delivered")) && Boolean.TRUE.equals(t.get("materials_delivered")));
        boolean produced = hasTasks && tasks.stream().allMatch(t -> TASK_PRODUCED.contains(str(t.get("status"))));
        double ordered = items.stream().mapToDouble(i -> num(i.get("quantity"))).sum();
        double received = items.stream().mapToDouble(i -> num(i.get("warehouse_received_qty"))).sum();
        boolean inWarehouse = ordered > 0 && received >= ordered;

        LocalDateTime now = GuatemalaDateTime.now();
        LocalDateTime lastMove = raws.stream().map(Raw::at).filter(Objects::nonNull)
                .max(Comparator.naturalOrder()).orElse(null);
        LocalDateTime lastRejection = raws.stream().filter(r -> "REJECTED".equals(r.outcome()))
                .map(Raw::at).max(Comparator.naturalOrder()).orElse(null);
        // Avance real: lo que hizo producción, materiales o bodega (editar la venta o escanear no destraba nada).
        LocalDateTime lastProgress = raws.stream().filter(r -> "OK".equals(r.outcome())
                        && !"VENTAS".equals(r.area()) && !"Escaneó la venta en la app".equals(r.title()))
                .map(Raw::at).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
        // Un rechazo cuenta mientras nada haya avanzado después de él.
        boolean pendingRejection = lastRejection != null
                && (lastProgress == null || lastRejection.isAfter(lastProgress));

        String status;
        String headline;
        String detail;
        LocalDateTime since = lastProgress != null ? lastProgress : lastMove;
        String currentStep;

        if (done) {
            status = "DONE";
            headline = sale != null ? "Enviado" : "Terminada";
            LocalDateTime dispatchedAt = sale != null ? time(sale.get("dispatched_at")) : null;
            detail = dispatchedAt != null ? "Salió el " + WHEN.format(dispatchedAt) + "." : null;
            currentStep = null;
        } else if (cancelled) {
            status = "CANCELLED";
            headline = sale != null ? "Venta " + saleStatus.toLowerCase(Locale.ROOT) : "Orden cancelada";
            detail = null;
            currentStep = null;
        } else if (order == null) {
            status = pendingRejection ? "STUCK" : "IN_PROGRESS";
            headline = "Sin orden de producción";
            detail = "La venta todavía no tiene orden; sale de existencia o falta mandarla a producir.";
            currentStep = "venta";
        } else if (!hasTasks) {
            status = pendingRejection ? "STUCK" : "IN_PROGRESS";
            headline = "Sin tarea en producción";
            detail = "La orden todavía no tiene tarea asignada a una mesa.";
            currentStep = "insumos";
        } else if (!produced) {
            Map<String, Object> open = tasks.stream().filter(t -> TASK_OPEN.contains(str(t.get("status"))))
                    .findFirst().orElse(tasks.get(0));
            Long openId = asLong(open.get("id"));
            String taskStatus = str(open.get("status"));
            LocalDateTime taskSince = raws.stream()
                    .filter(r -> Objects.equals(r.taskId(), openId) && "OK".equals(r.outcome()))
                    .map(Raw::at).filter(Objects::nonNull).max(Comparator.naturalOrder())
                    .orElse(serverToGuatemala(time(open.get("created_at"))));
            since = taskSince;
            String where = str(open.get("code")) + deskLabel(open.get("desk"));
            boolean stale = taskSince != null && Duration.between(taskSince, now).toHours() >= STALE_HOURS;
            if ("PENDING".equals(taskStatus)) {
                status = pendingRejection || stale ? "STUCK" : "IN_PROGRESS";
                headline = "STUCK".equals(status) ? "Detenida en producción" : "En producción, sin iniciar";
                detail = "La tarea " + where + " está pendiente" + sinceText(taskSince)
                        + ". Falta que producción la inicie y la termine.";
            } else {
                status = pendingRejection ? "STUCK" : "IN_PROGRESS";
                headline = "PAUSED".equals(taskStatus) ? "Producción en pausa" : "En producción";
                detail = "La tarea " + where + " está " + ("PAUSED".equals(taskStatus) ? "en pausa" : "en proceso")
                        + sinceText(taskSince) + ". Falta que producción la termine.";
            }
            currentStep = suppliesReady ? "produccion" : "insumos";
        } else if (!inWarehouse) {
            status = pendingRejection ? "STUCK" : "IN_PROGRESS";
            headline = "Producida, falta recibir en bodega";
            detail = "Producción ya terminó. Falta que Bodega PT la reciba" + sinceText(since) + ".";
            currentStep = "bodega";
        } else {
            status = pendingRejection ? "STUCK" : "IN_PROGRESS";
            headline = sale != null ? "En bodega, falta enviar" : "En bodega";
            detail = "La pieza ya está en Bodega PT" + sinceText(since) + ".";
            currentStep = "envio";
        }

        List<Step> steps = new ArrayList<>();
        String[][] defs = {
                {"venta", sale != null ? "Venta" : "Orden"},
                {"insumos", "Cuero y materiales"},
                {"produccion", "Producción"},
                {"bodega", "Bodega"},
                {"envio", sale != null ? "Enviado" : "Terminada"},
        };
        boolean reached = false;
        for (String[] def : defs) {
            String state;
            if (done) {
                state = "DONE";
            } else if (def[0].equals(currentStep)) {
                state = "STUCK".equals(status) ? "BLOCKED" : "CURRENT";
                reached = true;
            } else {
                state = reached || currentStep == null ? "TODO" : "DONE";
            }
            steps.add(new Step(def[0], def[1], state));
        }

        return new OrderHistoryResponse(
                orderId,
                order != null ? str(order.get("code")) : null,
                order != null ? str(order.get("order_type")) : null,
                saleId,
                sale != null ? saleLabel(sale) : null,
                sale != null ? str(sale.get("customer_name")) : order != null ? str(order.get("customer_name")) : null,
                productSummary(items, sale),
                status, headline, detail, since, rejectedCount, steps, events);
    }

    // ==================== utilidades ====================

    /** Junta intentos iguales seguidos (misma persona, misma acción, mismo motivo) en uno con contador. */
    private static List<Event> merge(List<Raw> raws) {
        List<Event> out = new ArrayList<>();
        Raw first = null;
        Raw last = null;
        int count = 0;
        for (Raw raw : raws) {
            boolean same = last != null
                    && Objects.equals(last.userName(), raw.userName())
                    && Objects.equals(last.title(), raw.title())
                    && Objects.equals(last.outcome(), raw.outcome())
                    && Objects.equals(last.reason(), raw.reason())
                    && last.at() != null && raw.at() != null
                    && Duration.between(last.at(), raw.at()).toMinutes() < MERGE_MINUTES
                    && (!"OK".equals(raw.outcome()) || "Surtió materiales".equals(raw.title()));
            if (same) {
                count++;
                last = raw;
                continue;
            }
            if (first != null) {
                out.add(toEvent(first, last, count));
            }
            first = raw;
            last = raw;
            count = 1;
        }
        if (first != null) {
            out.add(toEvent(first, last, count));
        }
        return out;
    }

    private static Event toEvent(Raw first, Raw last, int count) {
        return new Event(last.at(), first.userName(), first.area(), first.title(), first.detail(),
                first.outcome(), first.reason(), count);
    }

    /** Sin la tabla (SQL aún sin correr) el historial sigue saliendo, solo sin estos movimientos. */
    private List<Map<String, Object>> stopMovements(Long orderId) {
        if (orderId == null) {
            return List.of();
        }
        try {
            return jdbc.queryForList("""
                    SELECT s.kind, s.reason, s.detail, s.total_units, s.created_at,
                           u.first_name, u.last_name, u.username
                    FROM production_order_stop s LEFT JOIN users u ON u.id = s.created_by
                    WHERE s.production_order_id = :id ORDER BY s.created_at, s.id
                    """, new MapSqlParameterSource("id", orderId));
        } catch (org.springframework.dao.DataAccessException e) {
            return List.of();
        }
    }

    private static String taskEventTitle(String type, String label) {
        if (type == null) {
            return "Movimiento en " + label;
        }
        return switch (type) {
            case TaskEventEntity.START -> "Inició " + label;
            case TaskEventEntity.PAUSE -> "Pausó " + label;
            case TaskEventEntity.RESUME -> "Reanudó " + label;
            case TaskEventEntity.COMPLETE -> "Terminó " + label;
            case TaskEventEntity.AWAITING_WAREHOUSE -> "Terminó " + label + "; espera a bodega";
            case TaskEventEntity.CANCEL -> "Canceló " + label;
            case TaskEventEntity.RESET -> "Regresó a pendiente " + label;
            case TaskEventEntity.ITEMS_ADDED -> "Agregó piezas a " + label;
            case TaskEventEntity.ITEM_MOVED -> "Movió la pieza a " + label;
            case TaskEventEntity.ITEMS_STOPPED -> "Quitó piezas de " + label;
            case TaskEventEntity.DELAY_MARKED -> "Se marcó atraso en " + label;
            case TaskEventEntity.DELAY_FORGIVEN -> "Perdonó el atraso de " + label;
            default -> "Movimiento en " + label;
        };
    }

    private static String taskLabel(Long taskId, Map<Long, String> codes, List<Map<String, Object>> tasks) {
        String code = codes.get(taskId);
        if (code == null) {
            return "una tarea que ya no existe";
        }
        Object desk = tasks.stream().filter(t -> Objects.equals(asLong(t.get("id")), taskId))
                .map(t -> t.get("desk")).filter(Objects::nonNull).findFirst().orElse(null);
        return "la tarea " + code + (desk != null ? " (mesa " + desk + ")" : "");
    }

    private String deskLabel(Object desk) {
        if (desk == null) {
            return " (sin mesa)";
        }
        List<String> names = jdbc.queryForList("""
                SELECT supervisor_name FROM production_desk_supervisor
                WHERE desk = :desk AND effective_date <= CURRENT_DATE
                ORDER BY effective_date DESC, id DESC LIMIT 1
                """, Map.of("desk", ((Number) desk).intValue()), String.class);
        String supervisor = names.isEmpty() ? null : names.get(0);
        return " (mesa " + desk + (supervisor != null && !supervisor.isBlank() ? " · " + supervisor.trim() : "") + ")";
    }

    private static String sinceText(LocalDateTime since) {
        return since != null ? " desde el " + WHEN.format(since) : "";
    }

    private static boolean mentionsAny(String detail, List<Map<String, Object>> items) {
        if (detail == null) {
            return false;
        }
        String upper = detail.toUpperCase(Locale.ROOT);
        return items.stream().map(i -> str(i.get("product_code"))).filter(Objects::nonNull)
                .anyMatch(code -> upper.contains(code.toUpperCase(Locale.ROOT)));
    }

    private static boolean hasTaskEventNear(List<Map<String, Object>> events, Long taskId, LocalDateTime at) {
        return events.stream().anyMatch(e -> Objects.equals(asLong(e.get("task_id")), taskId)
                && Math.abs(Duration.between(time(e.get("created_at")), at).getSeconds()) <= 5);
    }

    private static boolean near(List<LocalDateTime> times, LocalDateTime at) {
        return times.stream().anyMatch(t -> Math.abs(Duration.between(t, at).getSeconds()) <= 60);
    }

    private static String shipmentDetail(Map<String, Object> sale) {
        if (sale == null) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        if (str(sale.get("shipment_number")) != null) {
            parts.add(str(sale.get("shipment_number")));
        }
        if (str(sale.get("guide_number")) != null) {
            parts.add("guía " + str(sale.get("guide_number")));
        }
        if (str(sale.get("shipping_carrier")) != null) {
            parts.add(str(sale.get("shipping_carrier")).replace('_', ' '));
        }
        return parts.isEmpty() ? null : String.join(" · ", parts);
    }

    private static String productSummary(List<Map<String, Object>> items, Map<String, Object> sale) {
        if (items.isEmpty()) {
            return sale != null ? str(sale.get("product_name")) : null;
        }
        String text = items.stream().limit(3).map(i -> {
            String name = str(i.get("product_name"));
            String color = str(i.get("color_name"));
            double qty = num(i.get("quantity"));
            return (name != null ? name : str(i.get("product_code")))
                    + (color != null ? " " + color.toLowerCase(Locale.ROOT) : "")
                    + " × " + (qty == Math.floor(qty) ? String.valueOf((long) qty) : String.valueOf(qty));
        }).collect(Collectors.joining(", "));
        return items.size() > 3 ? text + " y " + (items.size() - 3) + " más" : text;
    }

    private static String saleLabel(Map<String, Object> sale) {
        String number = str(sale.get("sale_number"));
        return number != null ? number : String.valueOf(sale.get("id"));
    }

    private String userName(Long userId) {
        if (userId == null) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT first_name, last_name, username FROM users WHERE id = :id", Map.of("id", userId));
        return rows.isEmpty() ? null : fullName(rows.get(0));
    }

    private static String fullName(Map<String, Object> row) {
        String first = str(row.get("first_name"));
        String last = str(row.get("last_name"));
        String full = ((first != null ? first : "") + " " + (last != null ? last : "")).trim();
        return !full.isEmpty() ? full : str(row.get("username"));
    }

    private Map<String, Object> one(String sql, Map<String, ?> params) {
        List<Map<String, Object>> rows = jdbc.queryForList(sql, params);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static String join(Collection<Long> ids) {
        return ids.stream().map(String::valueOf).collect(Collectors.joining("|"));
    }

    private static LocalDateTime earliest(LocalDateTime a, LocalDateTime b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return a.isBefore(b) ? a : b;
    }

    /** {@code created_at} de orden y tarea se guarda con la hora del servidor, no la de Guatemala. */
    private static LocalDateTime serverToGuatemala(LocalDateTime serverTime) {
        return serverTime == null ? null
                : serverTime.atZone(ZoneId.systemDefault()).withZoneSameInstant(GUATEMALA).toLocalDateTime();
    }

    private static LocalDateTime time(Object value) {
        if (value instanceof Timestamp ts) {
            return ts.toLocalDateTime();
        }
        return value instanceof LocalDateTime ldt ? ldt : null;
    }

    private static Long asLong(Object value) {
        return value instanceof Number n ? n.longValue() : null;
    }

    private static double num(Object value) {
        return value instanceof Number n ? n.doubleValue() : 0d;
    }

    private static String str(Object value) {
        if (value == null) {
            return null;
        }
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }
}
