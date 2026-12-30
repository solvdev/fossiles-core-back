package com.fossiles.fossilescorebackend.application.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.util.ProductionOrderStopCalculator;
import com.fossiles.fossilescorebackend.application.util.ProductionOrderStopCalculator.Bucket;
import com.fossiles.fossilescorebackend.application.util.ProductionOrderStopCalculator.Freeable;
import com.fossiles.fossilescorebackend.application.util.ProductionOrderStopCalculator.StopException;
import com.fossiles.fossilescorebackend.application.util.ProductionOrderStopCalculator.Take;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ColorEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskEventEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ColorRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.TaskItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.TaskRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Parar una orden que aún no se termina y dejar solo un remanente. No hay estado «pausada»: el estado de la
 * orden lo recalculan sus tareas. Lo que se para se quita de la cantidad de la línea (así «Armar el día», el
 * avance y la orden por historial dejan de contarlo solos) y queda guardado para poder reanudarlo.
 *
 * <p>Lo que no se puede parar: lo ya recibido en bodega, lo que ya se empezó a trabajar (tarea iniciada, cuero o
 * materiales entregados, troquelado), lo comprometido en un envío parcial y las líneas de una venta en línea.
 * Las piezas de tareas que todavía no empiezan se sueltan solas.
 */
@Service
@RequiredArgsConstructor
public class ProductionOrderStopService {

    static final int MIN_REASON_LENGTH = 5;
    private static final String NO_SIZE = ProductionOrderStopCalculator.NO_SIZE;

    private final NamedParameterJdbcTemplate jdbc;
    private final ProductionOrderRepository orderRepository;
    private final ProductionOrderItemRepository itemRepository;
    private final TaskRepository taskRepository;
    private final TaskItemRepository taskItemRepository;
    private final ProductRepository productRepository;
    private final ColorRepository colorRepository;
    private final TaskWorkflowService taskWorkflowService;
    private final ProductionTaskLifecycleService lifecycleService;
    private final SecurityUtil securityUtil;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // ---------- lo que ve la pantalla ----------

    public record SizeView(String size, int ordered, int stopped) {
    }

    public record LineView(Long itemId, String productCode, String productName, String colorName, boolean hasSizes,
                           int ordered, int received, int started, int pendingTask, int withoutTask,
                           int committedToShip, int minimumKeep, int stopped, boolean locked, String lockedReason,
                           List<SizeView> sizes) {
    }

    public record MovementView(Long id, String kind, String reason, String detail, int totalUnits,
                               LocalDateTime createdAt, String userName) {
    }

    public record View(Long orderId, String code, String status, String customerName, boolean canStop,
                       String blockedReason, int totalOrdered, int totalStopped, List<String> warnings,
                       List<LineView> lines, List<MovementView> movements) {
    }

    // ---------- lo que manda la pantalla ----------

    /** {@code keep}: lo que sí sigue por talla; la talla "" es la línea sin tallas. */
    public record StopLine(Long itemId, Map<String, Integer> keep) {
    }

    public record StopRequest(String reason, List<StopLine> lines) {
    }

    /** {@code sizes}: lo que se reanuda por talla; la talla "" es la línea sin tallas. */
    public record ResumeLine(Long itemId, Map<String, Integer> sizes) {
    }

    public record ResumeRequest(String reason, List<ResumeLine> lines) {
    }

    // ---------- estado de una línea ----------

    private static final class LineState {
        ProductionOrderItemEntity item;
        Map<String, Integer> ordered;
        int received;
        int started;
        int committed;
        boolean locked;
        final List<Freeable> freeable = new ArrayList<>();
        final Map<String, Integer> stoppedPending = new LinkedHashMap<>();

        int orderedTotal() {
            return ProductionOrderStopCalculator.total(ordered);
        }

        int freeableTotal() {
            return freeable.stream().mapToInt(Freeable::quantity).sum();
        }

        int minimumKeep() {
            if (locked) {
                return orderedTotal();
            }
            return ProductionOrderStopCalculator.minimumToKeep(orderedTotal(), received, started, committed);
        }
    }

    private static final class Loaded {
        ProductionOrderEntity order;
        final Map<Long, LineState> lines = new LinkedHashMap<>();
        final Map<Long, TaskEntity> tasks = new HashMap<>();
        final Map<Long, TaskItemEntity> taskItems = new HashMap<>();
    }

    @Transactional(readOnly = true)
    public View view(Long orderId) throws ResourceNotFoundException {
        return toView(load(orderId));
    }

    @Transactional(rollbackFor = Exception.class)
    public View stop(Long orderId, StopRequest request) throws ResourceNotFoundException, BusinessException {
        String reason = requireReason(request == null ? null : request.reason());
        Loaded loaded = load(orderId);
        String blocked = blockedReason(loaded.order);
        if (blocked != null) {
            throw new BusinessException(blocked);
        }
        if (request.lines() == null || request.lines().isEmpty()) {
            throw new BusinessException("Indique cuánto sigue en al menos una línea.");
        }
        Map<Long, String> labels = labels(loaded);
        LocalDateTime now = GuatemalaDateTime.now();
        Long userId = securityUtil.getCurrentUserId();

        Map<Long, Map<String, Integer>> stoppedByItem = new LinkedHashMap<>();
        try {
            for (StopLine line : request.lines()) {
                LineState state = line.itemId() == null ? null : loaded.lines.get(line.itemId());
                if (state == null) {
                    throw new BusinessException("Una de las líneas ya no pertenece a la orden. Vuelva a abrir la ventana.");
                }
                String label = labels.get(line.itemId());
                Map<String, Integer> stopped = ProductionOrderStopCalculator.stopped(
                        state.ordered, line.keep(), state.minimumKeep(), label);
                if (stopped.isEmpty()) {
                    continue;
                }
                if (state.locked) {
                    throw new BusinessException(label + ": viene de una venta en línea y no se puede parar aquí.");
                }
                stoppedByItem.merge(line.itemId(), stopped, ProductionOrderStopCalculator::add);
            }
        } catch (StopException e) {
            throw new BusinessException(e.getMessage());
        }
        if (stoppedByItem.isEmpty()) {
            throw new BusinessException("No hay nada que parar: todas las líneas siguen con su cantidad completa.");
        }

        List<String> detail = new ArrayList<>();
        int totalUnits = 0;
        Map<Long, Integer> cuts = new LinkedHashMap<>();
        List<Object[]> lineRows = new ArrayList<>();
        for (Map.Entry<Long, Map<String, Integer>> e : stoppedByItem.entrySet()) {
            LineState state = loaded.lines.get(e.getKey());
            int before = state.orderedTotal();
            Map<String, Integer> next = new LinkedHashMap<>(state.ordered);
            e.getValue().forEach((size, qty) -> next.merge(size, -qty, Integer::sum));
            applySizes(state.item, next);
            itemRepository.save(state.item);

            int stoppedUnits = ProductionOrderStopCalculator.total(e.getValue());
            int after = before - stoppedUnits;
            totalUnits += stoppedUnits;
            detail.add(labels.get(e.getKey()) + ": " + before + " → " + after);
            lineRows.add(new Object[]{e.getKey(), before, stoppedUnits, writeJson(e.getValue())});
            cuts.putAll(ProductionOrderStopCalculator.freeFromPendingTasks(
                    state.freeable, state.started + state.freeableTotal(), after));
        }

        Long stopId = insertMovement(orderId, "STOP", reason, String.join("; ", detail), totalUnits, now, userId);
        for (Object[] row : lineRows) {
            jdbc.update("""
                    INSERT INTO production_order_stop_line (stop_id, production_order_id, production_order_item_id,
                                                            quantity_before, stopped_quantity, stopped_sizes)
                    VALUES (:stop, :order, :item, :before, :qty, :sizes)
                    """, new MapSqlParameterSource("stop", stopId).addValue("order", orderId)
                    .addValue("item", row[0]).addValue("before", row[1]).addValue("qty", row[2])
                    .addValue("sizes", row[3]));
        }

        Set<TaskEntity> touched = releasePendingTaskPieces(loaded, cuts, reason, now);
        for (TaskEntity task : touched) {
            lifecycleService.syncProductionOrderStatusesOfTask(task);
        }
        lifecycleService.syncProductionOrderStatusFromTasks(orderId);
        return toView(load(orderId));
    }

    @Transactional(rollbackFor = Exception.class)
    public View resume(Long orderId, ResumeRequest request) throws ResourceNotFoundException, BusinessException {
        String reason = requireReason(request == null ? null : request.reason());
        Loaded loaded = load(orderId);
        String status = normalize(loaded.order.getStatus());
        if ("CANCELLED".equals(status) || "DRAFT".equals(status)) {
            throw new BusinessException("La orden está cancelada o en borrador: no se puede reanudar.");
        }
        if (request.lines() == null || request.lines().isEmpty()) {
            throw new BusinessException("Indique qué se reanuda.");
        }
        Map<Long, String> labels = labels(loaded);
        Map<Long, List<Bucket>> buckets = bucketsByItem(orderId);
        Map<Long, Map<String, Integer>> resumedSoFar = resumedByLineId(orderId);
        LocalDateTime now = GuatemalaDateTime.now();

        List<String> detail = new ArrayList<>();
        int totalUnits = 0;
        try {
            for (ResumeLine line : request.lines()) {
                LineState state = line.itemId() == null ? null : loaded.lines.get(line.itemId());
                if (state == null) {
                    throw new BusinessException("Una de las líneas ya no pertenece a la orden. Vuelva a abrir la ventana.");
                }
                Map<String, Integer> asked = positive(line.sizes());
                if (asked.isEmpty()) {
                    continue;
                }
                String label = labels.get(line.itemId());
                List<Take> takes = ProductionOrderStopCalculator.allocateResume(
                        buckets.getOrDefault(line.itemId(), List.of()), asked, label);
                for (Take take : takes) {
                    Map<String, Integer> resumed = ProductionOrderStopCalculator.add(
                            resumedSoFar.get(take.bucketId()), take.sizes());
                    resumedSoFar.put(take.bucketId(), resumed);
                    jdbc.update("""
                            UPDATE production_order_stop_line
                            SET resumed_sizes = :sizes, resumed_quantity = :qty WHERE id = :id
                            """, new MapSqlParameterSource("id", take.bucketId())
                            .addValue("sizes", writeJson(resumed))
                            .addValue("qty", ProductionOrderStopCalculator.total(resumed)));
                }
                int before = state.orderedTotal();
                boolean sized = asked.keySet().stream().anyMatch(k -> !k.isEmpty());
                Map<String, Integer> base = sized ? rawSizes(state.item) : new LinkedHashMap<>(state.ordered);
                applySizes(state.item, ProductionOrderStopCalculator.add(base, asked));
                itemRepository.save(state.item);
                int units = ProductionOrderStopCalculator.total(asked);
                totalUnits += units;
                detail.add(label + ": " + before + " → " + (before + units));
            }
        } catch (StopException e) {
            throw new BusinessException(e.getMessage());
        }
        if (totalUnits == 0) {
            throw new BusinessException("Indique qué se reanuda.");
        }
        insertMovement(orderId, "RESUME", reason, String.join("; ", detail), totalUnits, now,
                securityUtil.getCurrentUserId());

        // Una orden ya cerrada vuelve a tener piezas por hacer.
        if ("COMPLETED".equals(status)) {
            boolean hasTasks = loaded.tasks.values().stream().anyMatch(t -> !"CANCELLED".equals(t.getStatus()));
            loaded.order.setStatus(hasTasks ? "IN_PROGRESS" : "PENDING");
            orderRepository.save(loaded.order);
        }
        lifecycleService.syncProductionOrderStatusFromTasks(orderId);
        return toView(load(orderId));
    }

    /** Unidades que siguen paradas por orden, para marcar el listado. Si la tabla aún no existe, nada. */
    public Map<Long, Integer> stoppedUnitsByOrder(Collection<Long> orderIds) {
        Map<Long, Integer> out = new HashMap<>();
        if (orderIds == null || orderIds.isEmpty()) {
            return out;
        }
        try {
            jdbc.query("""
                    SELECT production_order_id, SUM(stopped_quantity - resumed_quantity) AS units
                    FROM production_order_stop_line
                    WHERE production_order_id IN (:ids)
                    GROUP BY production_order_id
                    HAVING SUM(stopped_quantity - resumed_quantity) > 0
                    """, new MapSqlParameterSource("ids", orderIds), rs -> {
                out.put(rs.getLong("production_order_id"), rs.getInt("units"));
            });
        } catch (DataAccessException e) {
            return new HashMap<>();
        }
        return out;
    }

    // ---------- carga ----------

    private Loaded load(Long orderId) throws ResourceNotFoundException {
        Loaded loaded = new Loaded();
        loaded.order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", orderId));
        List<ProductionOrderItemEntity> items = new ArrayList<>(itemRepository.findByProductionOrderId(orderId));
        items.sort(Comparator.comparing(ProductionOrderItemEntity::getId));
        for (ProductionOrderItemEntity item : items) {
            LineState state = new LineState();
            state.item = item;
            state.ordered = sizesOf(item);
            state.received = item.getWarehouseReceivedQty() == null ? 0 : Math.max(item.getWarehouseReceivedQty(), 0);
            state.locked = item.getOnlineSaleId() != null || item.getOnlineSaleItemId() != null;
            loaded.lines.put(item.getId(), state);
        }
        if (loaded.lines.isEmpty()) {
            return loaded;
        }
        loadTasks(loaded, orderId);
        loadCommitted(loaded, orderId);
        loadStoppedPending(loaded, orderId);
        return loaded;
    }

    /**
     * Reparte lo asignado a tareas (no canceladas) entre «ya empezado» y «todavía se puede soltar». En la tarea
     * de materiales de cinchos solo cuenta como empezado lo que ya recibió materiales.
     */
    private void loadTasks(Loaded loaded, Long orderId) {
        List<Long> itemIds = new ArrayList<>(loaded.lines.keySet());
        Set<Long> taskIds = new HashSet<>(taskItemRepository.findDistinctTaskIdsByProductionOrderItemIdIn(itemIds));
        List<TaskEntity> own = taskRepository.findByProductionOrderId(orderId);
        own.forEach(t -> taskIds.add(t.getId()));
        if (taskIds.isEmpty()) {
            return;
        }
        taskRepository.findAllById(taskIds).forEach(t -> loaded.tasks.put(t.getId(), t));
        List<TaskItemEntity> all = taskItemRepository.findByTaskIdIn(new ArrayList<>(taskIds));
        Set<Long> tasksWithItems = all.stream().map(TaskItemEntity::getTaskId).collect(Collectors.toSet());

        List<TaskItemEntity> mine = all.stream()
                .filter(ti -> ti.getProductionOrderItemId() != null
                        && loaded.lines.containsKey(ti.getProductionOrderItemId()))
                .sorted(Comparator
                        .comparing((TaskItemEntity ti) -> scheduledOf(loaded.tasks.get(ti.getTaskId())),
                                Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(TaskItemEntity::getId))
                .toList();
        for (TaskItemEntity ti : mine) {
            TaskEntity task = loaded.tasks.get(ti.getTaskId());
            if (task == null || "CANCELLED".equals(task.getStatus())) {
                continue;
            }
            int qty = ti.getQuantity() == null ? 0 : Math.max(ti.getQuantity(), 0);
            if (qty == 0) {
                continue;
            }
            LineState state = loaded.lines.get(ti.getProductionOrderItemId());
            if (isStarted(task, ti)) {
                state.started += qty;
            } else {
                state.freeable.add(new Freeable(ti.getId(), qty));
                loaded.taskItems.put(ti.getId(), ti);
            }
        }
        // Tareas viejas sin detalle de piezas: no se pueden partir, cuentan como empezadas.
        for (TaskEntity task : own) {
            if ("CANCELLED".equals(task.getStatus()) || tasksWithItems.contains(task.getId())) {
                continue;
            }
            LineState state = task.getProductionOrderItemId() == null ? null
                    : loaded.lines.get(task.getProductionOrderItemId());
            if (state != null && task.getQuantity() != null) {
                state.started += Math.max(task.getQuantity(), 0);
            }
        }
    }

    static boolean isCinchoMaterialsTask(TaskEntity task) {
        String obs = task.getObservations();
        return obs != null && obs.toLowerCase().contains("materiales cincho");
    }

    static boolean isStarted(TaskEntity task, TaskItemEntity item) {
        if (isCinchoMaterialsTask(task)) {
            return Boolean.TRUE.equals(item.getMaterialsDelivered());
        }
        return !"PENDING".equals(task.getStatus())
                || task.getStartedAt() != null
                || Boolean.TRUE.equals(task.getLeatherDelivered())
                || Boolean.TRUE.equals(item.getLeatherDelivered())
                || Boolean.TRUE.equals(item.getMaterialsDelivered())
                || Boolean.TRUE.equals(item.getDieCutReady());
    }

    private static LocalDate scheduledOf(TaskEntity task) {
        return task == null ? null : task.getScheduledDate();
    }

    /** Lo apartado en envíos parciales (borrador, confirmado o enviado) no se puede parar. */
    private void loadCommitted(Loaded loaded, Long orderId) {
        jdbc.query("""
                SELECT l.production_order_item_id, l.quantity, l.sizes_data
                FROM production_order_partial_release_line l
                JOIN production_order_partial_release r ON r.id = l.release_id
                WHERE r.production_order_id = :id AND r.status IN ('DRAFT', 'CONFIRMED', 'SHIPPED')
                """, new MapSqlParameterSource("id", orderId), rs -> {
            LineState state = loaded.lines.get(rs.getLong("production_order_item_id"));
            if (state == null) {
                return;
            }
            int fromSizes = ProductionOrderStopCalculator.total(readJson(rs.getString("sizes_data")));
            state.committed += fromSizes > 0 ? fromSizes : Math.max(rs.getInt("quantity"), 0);
        });
    }

    private void loadStoppedPending(Loaded loaded, Long orderId) {
        jdbc.query("""
                SELECT production_order_item_id, stopped_sizes, resumed_sizes
                FROM production_order_stop_line WHERE production_order_id = :id ORDER BY id
                """, new MapSqlParameterSource("id", orderId), rs -> {
            LineState state = loaded.lines.get(rs.getLong("production_order_item_id"));
            if (state == null) {
                return;
            }
            ProductionOrderStopCalculator.pending(readJson(rs.getString("stopped_sizes")),
                            readJson(rs.getString("resumed_sizes")))
                    .forEach((size, qty) -> state.stoppedPending.merge(size, qty, Integer::sum));
        });
    }

    private Map<Long, List<Bucket>> bucketsByItem(Long orderId) {
        Map<Long, List<Bucket>> out = new HashMap<>();
        jdbc.query("""
                SELECT id, production_order_item_id, stopped_sizes, resumed_sizes
                FROM production_order_stop_line WHERE production_order_id = :id ORDER BY id
                """, new MapSqlParameterSource("id", orderId), rs -> {
            Map<String, Integer> pending = ProductionOrderStopCalculator.pending(
                    readJson(rs.getString("stopped_sizes")), readJson(rs.getString("resumed_sizes")));
            if (!pending.isEmpty()) {
                out.computeIfAbsent(rs.getLong("production_order_item_id"), k -> new ArrayList<>())
                        .add(new Bucket(rs.getLong("id"), pending));
            }
        });
        return out;
    }

    private Map<Long, Map<String, Integer>> resumedByLineId(Long orderId) {
        Map<Long, Map<String, Integer>> out = new HashMap<>();
        jdbc.query("SELECT id, resumed_sizes FROM production_order_stop_line WHERE production_order_id = :id",
                new MapSqlParameterSource("id", orderId), rs -> {
                    out.put(rs.getLong("id"), readJson(rs.getString("resumed_sizes")));
                });
        return out;
    }

    // ---------- tareas ----------

    /**
     * Quita de las tareas que aún no empiezan las piezas que ya no siguen. Una tarea que se queda sin piezas se
     * cancela (conserva sus líneas como registro); la de materiales de cinchos solo se ajusta.
     */
    private Set<TaskEntity> releasePendingTaskPieces(Loaded loaded, Map<Long, Integer> cuts, String reason,
                                                     LocalDateTime now) {
        Set<TaskEntity> touched = new HashSet<>();
        if (cuts.isEmpty()) {
            return touched;
        }
        Map<Long, Map<Long, Integer>> cutsByTask = new LinkedHashMap<>();
        for (Map.Entry<Long, Integer> cut : cuts.entrySet()) {
            TaskItemEntity ti = loaded.taskItems.get(cut.getKey());
            if (ti != null) {
                cutsByTask.computeIfAbsent(ti.getTaskId(), k -> new LinkedHashMap<>()).put(ti.getId(), cut.getValue());
            }
        }
        for (Map.Entry<Long, Map<Long, Integer>> e : cutsByTask.entrySet()) {
            TaskEntity task = loaded.tasks.get(e.getKey());
            if (task == null) {
                continue;
            }
            List<TaskItemEntity> items = new ArrayList<>(taskItemRepository.findByTaskId(task.getId()));
            Map<Long, Integer> remaining = new HashMap<>();
            int removed = 0;
            for (TaskItemEntity ti : items) {
                int qty = ti.getQuantity() == null ? 0 : ti.getQuantity();
                int cut = e.getValue().getOrDefault(ti.getId(), 0);
                remaining.put(ti.getId(), Math.max(qty - cut, 0));
                removed += Math.min(cut, qty);
            }
            boolean materialsTask = isCinchoMaterialsTask(task);
            boolean emptied = remaining.values().stream().allMatch(v -> v == 0);
            if (emptied && !materialsTask) {
                String previous = task.getStatus();
                task.setStatus("CANCELLED");
                task.setDesk(null);
                taskWorkflowService.onStatusChange(task, previous, "CANCELLED",
                        "Orden parada: " + reason, now);
                taskRepository.save(task);
                touched.add(task);
                continue;
            }
            List<TaskItemEntity> kept = new ArrayList<>();
            for (TaskItemEntity ti : items) {
                int left = remaining.get(ti.getId());
                int qty = ti.getQuantity() == null ? 0 : ti.getQuantity();
                if (left == qty) {
                    kept.add(ti);
                } else if (left == 0) {
                    taskItemRepository.delete(ti);
                } else {
                    if (ti.getEstimatedHours() != null && qty > 0) {
                        ti.setEstimatedHours(Math.round(ti.getEstimatedHours() * left / qty * 100.0) / 100.0);
                    }
                    ti.setQuantity(left);
                    taskItemRepository.save(ti);
                    kept.add(ti);
                }
            }
            int total = kept.stream().map(TaskItemEntity::getQuantity).filter(Objects::nonNull)
                    .mapToInt(Integer::intValue).sum();
            task.setQuantity(materialsTask ? total : Math.max(total, 1));
            if (!materialsTask) {
                task.setEstimatedHours(Math.round(kept.stream().map(TaskItemEntity::getEstimatedHours)
                        .filter(Objects::nonNull).mapToDouble(Double::doubleValue).sum() * 100.0) / 100.0);
                if (!kept.isEmpty()) {
                    TaskItemEntity primary = kept.get(0);
                    task.setProductionOrderItemId(primary.getProductionOrderItemId());
                    task.setProductId(primary.getProductId());
                    task.setProductCode(primary.getProductCode());
                    task.setProductName(primary.getProductName());
                    task.setColorId(primary.getColorId());
                    task.setColorName(primary.getColorName());
                }
            }
            taskRepository.save(task);
            taskWorkflowService.record(task.getId(), TaskEventEntity.ITEMS_STOPPED, reason,
                    "Se quitaron " + removed + " piezas porque la orden " + loaded.order.getCode() + " se paró", now);
            touched.add(task);
        }
        return touched;
    }

    // ---------- vista ----------

    private View toView(Loaded loaded) {
        ProductionOrderEntity order = loaded.order;
        Map<Long, ProductEntity> products = productRepository.findAllById(loaded.lines.values().stream()
                        .map(s -> s.item.getProductId()).filter(Objects::nonNull).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(ProductEntity::getId, Function.identity()));
        Map<Long, ColorEntity> colors = colorRepository.findAllById(loaded.lines.values().stream()
                        .map(s -> s.item.getColorId()).filter(Objects::nonNull).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(ColorEntity::getId, Function.identity()));

        List<LineView> lines = new ArrayList<>();
        int totalOrdered = 0;
        int totalStopped = 0;
        for (LineState state : loaded.lines.values()) {
            ProductEntity product = state.item.getProductId() == null ? null : products.get(state.item.getProductId());
            ColorEntity color = state.item.getColorId() == null ? null : colors.get(state.item.getColorId());
            int ordered = state.orderedTotal();
            int stopped = ProductionOrderStopCalculator.total(state.stoppedPending);
            if (ordered == 0 && stopped == 0) {
                continue;
            }
            int pendingTask = state.freeableTotal();
            boolean hasSizes = state.ordered.keySet().stream().anyMatch(k -> !k.isEmpty())
                    || state.stoppedPending.keySet().stream().anyMatch(k -> !k.isEmpty());
            Set<String> sizeKeys = new java.util.LinkedHashSet<>(state.ordered.keySet());
            sizeKeys.addAll(state.stoppedPending.keySet());
            if (hasSizes) {
                sizeKeys.remove(NO_SIZE);
            }
            List<SizeView> sizes = sizeKeys.stream()
                    .map(k -> new SizeView(k, state.ordered.getOrDefault(k, 0), state.stoppedPending.getOrDefault(k, 0)))
                    .toList();
            lines.add(new LineView(state.item.getId(), product == null ? null : product.getCode(),
                    product == null ? null : product.getName(), color == null ? null : color.getName(), hasSizes,
                    ordered, state.received, state.started, pendingTask,
                    Math.max(ordered - state.started - pendingTask, 0), state.committed, state.minimumKeep(),
                    stopped, state.locked, state.locked ? "Viene de una venta en línea" : null, sizes));
            totalOrdered += ordered;
            totalStopped += stopped;
        }

        String blocked = blockedReason(order);
        List<String> warnings = new ArrayList<>();
        if (order.getDistributionId() != null) {
            warnings.add("Esta orden surte una distribución a kioscos: lo que pare ya no llegará a esos envíos.");
        }
        if (order.getCustomerId() != null || (order.getCustomerName() != null && !order.getCustomerName().isBlank()
                && !order.getCustomerName().toUpperCase().contains("KIOSCO"))) {
            warnings.add("Es una orden de cliente: lo que pare deja de producirse y de poder enviarse.");
        }
        warnings.add("El cuero y los materiales ya entregados no se devuelven solos.");
        return new View(order.getId(), order.getCode(), order.getStatus(), order.getCustomerName(), blocked == null,
                blocked, totalOrdered, totalStopped, warnings, lines, movements(order.getId()));
    }

    private List<MovementView> movements(Long orderId) {
        return jdbc.query("""
                SELECT s.id, s.kind, s.reason, s.detail, s.total_units, s.created_at,
                       u.first_name, u.last_name, u.username
                FROM production_order_stop s LEFT JOIN users u ON u.id = s.created_by
                WHERE s.production_order_id = :id ORDER BY s.created_at DESC, s.id DESC
                """, new MapSqlParameterSource("id", orderId), (rs, i) -> {
            String name = ((rs.getString("first_name") == null ? "" : rs.getString("first_name")) + " "
                    + (rs.getString("last_name") == null ? "" : rs.getString("last_name"))).trim();
            Timestamp at = rs.getTimestamp("created_at");
            return new MovementView(rs.getLong("id"), rs.getString("kind"), rs.getString("reason"),
                    rs.getString("detail"), rs.getInt("total_units"), at == null ? null : at.toLocalDateTime(),
                    name.isEmpty() ? rs.getString("username") : name);
        });
    }

    private static String blockedReason(ProductionOrderEntity order) {
        String status = normalize(order.getStatus());
        return switch (status) {
            case "CANCELLED" -> "La orden está cancelada.";
            case "COMPLETED" -> "La orden ya está terminada: no queda nada que parar.";
            case "DRAFT" -> "La orden está en borrador.";
            default -> null;
        };
    }

    private Map<Long, String> labels(Loaded loaded) {
        Map<Long, ProductEntity> products = productRepository.findAllById(loaded.lines.values().stream()
                        .map(s -> s.item.getProductId()).filter(Objects::nonNull).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(ProductEntity::getId, Function.identity()));
        Map<Long, ColorEntity> colors = colorRepository.findAllById(loaded.lines.values().stream()
                        .map(s -> s.item.getColorId()).filter(Objects::nonNull).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(ColorEntity::getId, Function.identity()));
        Map<Long, String> out = new HashMap<>();
        for (LineState state : loaded.lines.values()) {
            ProductEntity product = state.item.getProductId() == null ? null : products.get(state.item.getProductId());
            ColorEntity color = state.item.getColorId() == null ? null : colors.get(state.item.getColorId());
            String label = product == null ? "Línea " + state.item.getId()
                    : (Objects.toString(product.getCode(), "") + " " + Objects.toString(product.getName(), "")).trim();
            out.put(state.item.getId(), color == null ? label : label + " " + color.getName());
        }
        return out;
    }

    // ---------- utilidades ----------

    private Long insertMovement(Long orderId, String kind, String reason, String detail, int units,
                                LocalDateTime at, Long userId) {
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.update("""
                INSERT INTO production_order_stop (production_order_id, kind, reason, detail, total_units,
                                                   created_at, created_by)
                VALUES (:order, :kind, :reason, :detail, :units, :at, :by)
                """, new MapSqlParameterSource("order", orderId).addValue("kind", kind)
                .addValue("reason", reason).addValue("detail", detail).addValue("units", units)
                .addValue("at", Timestamp.valueOf(at)).addValue("by", userId), key, new String[]{"id"});
        return Objects.requireNonNull(key.getKey()).longValue();
    }

    private static String requireReason(String reason) throws BusinessException {
        String clean = reason == null ? "" : reason.trim();
        if (clean.length() < MIN_REASON_LENGTH) {
            throw new BusinessException("Escriba el motivo (al menos " + MIN_REASON_LENGTH + " letras).");
        }
        return clean.length() > 500 ? clean.substring(0, 500) : clean;
    }

    private static String normalize(String status) {
        return status == null ? "" : status.trim().toUpperCase();
    }

    private static Map<String, Integer> positive(Map<String, Integer> sizes) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (sizes != null) {
            sizes.forEach((k, v) -> {
                if (v != null && v != 0) {
                    out.put(k == null ? NO_SIZE : k, v);
                }
            });
        }
        return out;
    }

    /** Las tallas tal como están guardadas (aunque sumen cero). */
    private Map<String, Integer> rawSizes(ProductionOrderItemEntity item) {
        return readJson(item.getSizesData());
    }

    /** Pedido por talla: las tallas si suman algo; si no, la cantidad en la talla "". */
    Map<String, Integer> sizesOf(ProductionOrderItemEntity item) {
        Map<String, Integer> raw = rawSizes(item);
        if (ProductionOrderStopCalculator.total(raw) > 0) {
            return raw;
        }
        Map<String, Integer> out = new LinkedHashMap<>();
        out.put(NO_SIZE, item.getQuantity() == null ? 0 : Math.max(item.getQuantity(), 0));
        return out;
    }

    private void applySizes(ProductionOrderItemEntity item, Map<String, Integer> sizes) {
        boolean sized = sizes.keySet().stream().anyMatch(k -> !k.isEmpty());
        if (sized) {
            Map<String, Integer> clean = new LinkedHashMap<>(sizes);
            clean.remove(NO_SIZE);
            item.setSizesData(writeJson(clean));
        }
        item.setQuantity(ProductionOrderStopCalculator.total(sizes));
    }

    private Map<String, Integer> readJson(String json) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (json == null || json.isBlank()) {
            return out;
        }
        try {
            Map<String, Number> parsed = objectMapper.readValue(json, new TypeReference<LinkedHashMap<String, Number>>() {
            });
            parsed.forEach((k, v) -> out.put(k == null ? NO_SIZE : k, v == null ? 0 : Math.max(v.intValue(), 0)));
        } catch (Exception ignored) {
            // un JSON roto se trata como sin tallas
        }
        return out;
    }

    private String writeJson(Map<String, Integer> sizes) {
        try {
            return objectMapper.writeValueAsString(sizes);
        } catch (Exception e) {
            throw new IllegalStateException("No se pudieron guardar las tallas", e);
        }
    }
}
