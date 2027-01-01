package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.request.LeatherRequisitionRequest;
import com.fossiles.fossilescorebackend.application.dto.response.LeatherQueueTaskResponse;
import com.fossiles.fossilescorebackend.application.dto.response.LeatherRequisitionResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LeatherInventoryEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LeatherMovementEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LeatherRequisitionEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.MaterialEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.LeatherInventoryRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.LeatherMovementRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.LeatherRequisitionRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.MaterialRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.TaskItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.TaskRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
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
 * Requisición de cuero: Materiales entrega a producción los pies² exactos que pide cada tarea.
 *
 * <p>La cola trae las tareas pendientes con productos sin cuero y lo que pide la receta de cada uno.
 * Registrar un vale entrega varios productos de una vez (todo o nada), cada uno por
 * {@link TaskLeatherDeliveryService#deliverByRequisition}, que descuenta el kardex y deja la salida ligada al vale.
 */
@Service
@RequiredArgsConstructor
public class LeatherRequisitionService {

    private static final int CHUNK = 500;
    private static final String SALIDA = "SALIDA";
    private static final String ANULADO = "ANULADO";

    private final TaskLeatherDeliveryService taskLeatherDeliveryService;
    private final LeatherRequirementService leatherRequirementService;
    private final LeatherRequisitionRepository requisitionRepository;
    private final LeatherMovementRepository movementRepository;
    private final LeatherInventoryRepository inventoryRepository;
    private final MaterialRepository materialRepository;
    private final TaskRepository taskRepository;
    private final TaskItemRepository taskItemRepository;
    private final ProductRepository productRepository;
    private final ProductionOrderRepository productionOrderRepository;
    private final ProductionOrderItemRepository productionOrderItemRepository;
    private final SecurityUtil securityUtil;

    // ─── Cola «Cuero por entregar» ────────────────────────────────────────────

    @Transactional(readOnly = true)
    public LeatherQueueTaskResponse.Queue queue() {
        List<TaskEntity> tasks = taskRepository.findPendingWithoutLeather();
        List<Long> taskIds = tasks.stream().map(TaskEntity::getId).filter(Objects::nonNull).toList();
        Map<Long, List<TaskItemEntity>> itemsByTask = byIds(taskIds, taskItemRepository::findByTaskIdIn).stream()
                .filter(i -> i.getTaskId() != null)
                .collect(Collectors.groupingBy(TaskItemEntity::getTaskId));

        Map<Long, ProductEntity> products = new HashMap<>();
        Set<Long> productIds = new HashSet<>();
        Set<Long> orderItemIds = new HashSet<>();
        List<Long> itemIds = new ArrayList<>();
        for (List<TaskItemEntity> items : itemsByTask.values()) {
            for (TaskItemEntity item : items) {
                if (item.getProductId() != null) productIds.add(item.getProductId());
                if (item.getProductionOrderItemId() != null) orderItemIds.add(item.getProductionOrderItemId());
                if (item.getId() != null) itemIds.add(item.getId());
            }
        }
        productRepository.findAllById(productIds).forEach(p -> products.put(p.getId(), p));
        Map<Long, Long> orderOfLine = new HashMap<>();
        productionOrderItemRepository.findAllById(orderItemIds)
                .forEach(l -> orderOfLine.put(l.getId(), l.getProductionOrderId()));

        Set<Long> orderIds = new HashSet<>(orderOfLine.values());
        tasks.forEach(t -> { if (t.getProductionOrderId() != null) orderIds.add(t.getProductionOrderId()); });
        orderIds.remove(null);
        Map<Long, ProductionOrderEntity> orders = new HashMap<>();
        productionOrderRepository.findAllById(orderIds).forEach(o -> orders.put(o.getId(), o));

        // Cuero ya entregado a la OP desde el kardex (sin producto): esos productos quedan cubiertos.
        Set<String> coveredByOrder = new HashSet<>();
        for (LeatherMovementEntity m : byIds(orderIds, ids ->
                movementRepository.findByProductionOrderIdInAndMovementTypeAndTaskItemIdIsNull(ids, SALIDA))) {
            coveredByOrder.add(m.getProductionOrderId() + ":" + m.getMaterialId());
        }

        Map<Long, List<LeatherMovementEntity>> deliveredByItem = new HashMap<>();
        for (LeatherMovementEntity m : byIds(itemIds, ids -> movementRepository.findByTaskItemIdInAndMovementType(ids, SALIDA))) {
            deliveredByItem.computeIfAbsent(m.getTaskItemId(), k -> new ArrayList<>()).add(m);
        }
        Map<Long, String> requisitionCodes = new HashMap<>();
        requisitionRepository.findAllById(deliveredByItem.values().stream().flatMap(List::stream).map(LeatherMovementEntity::getRequisitionId)
                        .filter(Objects::nonNull).collect(Collectors.toSet()))
                .forEach(r -> requisitionCodes.put(r.getId(), r.getCode()));

        List<LeatherInventoryEntity> inventory = inventoryRepository.findAll();
        Set<Long> materialIds = inventory.stream().map(LeatherInventoryEntity::getMaterialId)
                .filter(Objects::nonNull).collect(Collectors.toSet());

        List<LeatherQueueTaskResponse> out = new ArrayList<>();
        for (TaskEntity task : tasks) {
            ProductionOrderEntity order = orders.get(task.getProductionOrderId());
            List<LeatherQueueTaskResponse.Item> lines = new ArrayList<>();
            LocalDate plannedCut = null;
            List<TaskItemEntity> items = new ArrayList<>(itemsByTask.getOrDefault(task.getId(), List.of()));
            items.sort(Comparator.comparing(TaskItemEntity::getId, Comparator.nullsLast(Comparator.naturalOrder())));
            for (TaskItemEntity item : items) {
                Long lineOrder = item.getProductionOrderItemId() != null
                        ? orderOfLine.getOrDefault(item.getProductionOrderItemId(), task.getProductionOrderId())
                        : task.getProductionOrderId();
                LeatherQueueTaskResponse.Item line = queueItem(item, products.get(item.getProductId()), lineOrder,
                        coveredByOrder, deliveredByItem.getOrDefault(item.getId(), List.of()), requisitionCodes);
                if (line.getMaterialId() != null) materialIds.add(line.getMaterialId());
                lines.add(line);
                if (!Boolean.TRUE.equals(item.getLeatherDelivered()) && item.getDieCutPlannedDate() != null
                        && (plannedCut == null || item.getDieCutPlannedDate().isBefore(plannedCut))) {
                    plannedCut = item.getDieCutPlannedDate();
                }
            }
            out.add(LeatherQueueTaskResponse.builder()
                    .taskId(task.getId())
                    .taskCode(task.getCode())
                    .productionOrderId(task.getProductionOrderId())
                    .productionOrderCode(task.getProductionOrderCode())
                    .orderType(order != null ? order.getOrderType() : null)
                    .customerName(order != null ? order.getCustomerName() : null)
                    .desk(task.getDesk())
                    .scheduledDate(task.getScheduledDate())
                    .deliveryDate(task.getDeliveryDate())
                    .dieCutPlannedDate(plannedCut)
                    .status(task.getStatus())
                    .items(lines)
                    .build());
        }

        Map<Long, MaterialEntity> materials = new HashMap<>();
        materialRepository.findAllById(materialIds).forEach(m -> materials.put(m.getId(), m));
        for (LeatherQueueTaskResponse task : out) {
            for (LeatherQueueTaskResponse.Item item : task.getItems()) {
                MaterialEntity m = materials.get(item.getMaterialId());
                if (m != null) item.setMaterialName(m.getName());
            }
        }
        List<LeatherQueueTaskResponse.Stock> stock = inventory.stream()
                .filter(i -> i.getMaterialId() != null)
                .map(i -> {
                    MaterialEntity m = materials.get(i.getMaterialId());
                    return LeatherQueueTaskResponse.Stock.builder()
                            .materialId(i.getMaterialId())
                            .materialName(m != null ? m.getName() : "Material " + i.getMaterialId())
                            .materialSku(m != null ? m.getSku() : null)
                            .availableFt2(i.getQuantityAvailable() != null ? i.getQuantityAvailable() : BigDecimal.ZERO)
                            .build();
                })
                .sorted(Comparator.comparing(LeatherQueueTaskResponse.Stock::getMaterialName, String.CASE_INSENSITIVE_ORDER))
                .toList();

        return LeatherQueueTaskResponse.Queue.builder()
                .materialsOwnsLeather(taskLeatherDeliveryService.materialsOwnsLeather())
                .canDeliver(taskLeatherDeliveryService.canHandleTaskLeather())
                .tasks(out)
                .stock(stock)
                .build();
    }

    private LeatherQueueTaskResponse.Item queueItem(TaskItemEntity item, ProductEntity product, Long orderId,
                                                    Set<String> coveredByOrder, List<LeatherMovementEntity> delivered,
                                                    Map<Long, String> requisitionCodes) {
        int qty = item.getQuantity() == null ? 0 : item.getQuantity();
        var builder = LeatherQueueTaskResponse.Item.builder()
                .taskItemId(item.getId())
                .productCode(item.getProductCode())
                .productName(item.getProductName())
                .colorName(item.getColorName())
                .quantity(qty)
                .dieCutReady(Boolean.TRUE.equals(item.getDieCutReady()));
        var need = product == null || qty <= 0 ? null : leatherRequirementService.resolvePerUnit(product, item.getColorId());
        if (need != null && !need.blocked() && !need.noneRequired()) {
            builder.materialId(need.materialId())
                    .ft2PerUnit(need.qtyFt2())
                    .ft2Total(need.qtyFt2().multiply(BigDecimal.valueOf(qty)).setScale(3, RoundingMode.HALF_UP));
            if (need.parts().size() > 1) {
                // Combinado X/Y sin receta propia: mitad de cada cuero; el vale saca una línea por cuero.
                builder.materialName(partNames(need)).note("Mitad y mitad: " + partNames(need));
            }
        }
        if (Boolean.TRUE.equals(item.getLeatherDelivered())) {
            builder.leatherStatus("ENTREGADO");
            if (!delivered.isEmpty()) {
                LeatherMovementEntity first = delivered.get(0);
                builder.materialId(delivered.size() == 1 ? first.getMaterialId() : null)
                        .deliveredFt2(delivered.stream().map(LeatherMovementEntity::getQuantity)
                                .filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add))
                        .requisitionCode(requisitionCodes.get(first.getRequisitionId()));
            }
            return builder.build();
        }
        if (need == null || need.noneRequired()) {
            return builder.leatherStatus("NO_LLEVA").note("No lleva cuero").build();
        }
        if (need.blocked()) {
            return builder.leatherStatus("SIN_RECETA").note(need.reason()).build();
        }
        if (orderId != null && need.parts().stream()
                .allMatch(part -> coveredByOrder.contains(orderId + ":" + part.materialId()))) {
            return builder.leatherStatus("CUBIERTO_OP").note("Cubierto por la entrega por OP del kardex").build();
        }
        return builder.leatherStatus("PENDIENTE").build();
    }

    /** «CUERO TOSTADO LISO + CUERO CAFE LISO» para un combinado. */
    private String partNames(LeatherRequirementService.LeatherNeed need) {
        return need.parts().stream()
                .map(part -> materialRepository.findById(part.materialId()).map(MaterialEntity::getName)
                        .orElse("Material " + part.materialId()))
                .collect(Collectors.joining(" + "));
    }

    // ─── Registrar el vale ────────────────────────────────────────────────────

    @Transactional(rollbackFor = Exception.class)
    public LeatherRequisitionResponse create(LeatherRequisitionRequest request) throws BusinessException {
        if (!taskLeatherDeliveryService.canHandleTaskLeather()) {
            throw new BusinessException("No tiene permiso para entregar cuero por requisición.");
        }
        String receivedBy = request == null || request.getReceivedBy() == null ? "" : request.getReceivedBy().trim();
        if (receivedBy.isEmpty()) {
            throw new BusinessException("Indique quién recibe el cuero.");
        }
        if (request.getLines() == null || request.getLines().isEmpty()) {
            throw new BusinessException("Elija al menos un producto para entregar cuero.");
        }
        Set<Long> seen = new HashSet<>();
        for (LeatherRequisitionRequest.Line line : request.getLines()) {
            if (line == null || line.getTaskId() == null || line.getTaskItemId() == null) {
                throw new BusinessException("Cada línea del vale debe indicar tarea y producto.");
            }
            if (!seen.add(line.getTaskItemId())) {
                throw new BusinessException("Un producto viene dos veces en el vale.");
            }
        }

        String deliveredBy = securityUtil.getCurrentUser()
                .map(u -> {
                    String full = ((u.getFirstName() == null ? "" : u.getFirstName()) + " "
                            + (u.getLastName() == null ? "" : u.getLastName())).trim();
                    return full.isEmpty() ? u.getUsername() : full;
                })
                .orElse(securityUtil.getCurrentUsername());
        String observations = request.getObservations() == null ? null : request.getObservations().trim();
        LeatherRequisitionEntity requisition = requisitionRepository.save(LeatherRequisitionEntity.builder()
                .receivedBy(cut(receivedBy, 150))
                .deliveredBy(cut(deliveredBy, 150))
                .observations(observations == null || observations.isEmpty() ? null : cut(observations, 500))
                .createdAt(GuatemalaDateTime.now())
                .createdBy(securityUtil.getCurrentUserId())
                .build());
        requisition.setCode(String.format("REQC-%05d", requisition.getId()));
        requisition = requisitionRepository.save(requisition);

        Map<Long, TaskEntity> tasks = new LinkedHashMap<>();
        List<LeatherRequisitionResponse.Line> lines = new ArrayList<>();
        for (LeatherRequisitionRequest.Line req : request.getLines()) {
            TaskEntity task = tasks.get(req.getTaskId());
            if (task == null) {
                task = taskRepository.findById(req.getTaskId())
                        .orElseThrow(() -> new BusinessException("Tarea no encontrada: " + req.getTaskId()));
                if (!"PENDING".equals(task.getStatus())) {
                    throw new BusinessException("La tarea " + task.getCode() + " ya no está pendiente: el cuero se entrega antes de empezar.");
                }
                tasks.put(task.getId(), task);
            }
            TaskItemEntity item = taskItemRepository.findById(req.getTaskItemId())
                    .orElseThrow(() -> new BusinessException("Producto de tarea no encontrado: " + req.getTaskItemId()));
            if (!Objects.equals(item.getTaskId(), task.getId())) {
                throw new BusinessException("El producto no pertenece a la tarea " + task.getCode() + ".");
            }
            var deliveredParts = taskLeatherDeliveryService.deliverByRequisition(task, item,
                    new TaskLeatherDeliveryService.RequisitionLine(requisition.getId(), requisition.getCode(),
                            requisition.getReceivedBy(), requisition.getDeliveredBy(),
                            req.getActualFt2(), req.getReason(), req.getManualMaterialId()));
            String reason = req.getReason() == null || req.getReason().isBlank() ? null : req.getReason().trim();
            // Un combinado X/Y sin receta propia sale en dos líneas del vale (una por cuero).
            for (var delivered : deliveredParts) {
            lines.add(LeatherRequisitionResponse.Line.builder()
                    .taskId(task.getId())
                    .taskCode(task.getCode())
                    .productionOrderCode(task.getProductionOrderCode())
                    .desk(task.getDesk())
                    .taskItemId(item.getId())
                    .productCode(item.getProductCode())
                    .productName(item.getProductName())
                    .colorName(item.getColorName())
                    .quantity(item.getQuantity())
                    .materialId(delivered.materialId())
                    .expectedFt2(delivered.expectedFt2())
                    .deliveredFt2(delivered.deliveredFt2())
                    .note(delivered.note() != null ? delivered.note() : reason)
                    .status(delivered.deliveredFt2() != null && delivered.deliveredFt2().signum() > 0 ? "ACTIVA" : "SIN_SALIDA")
                    .build());
            }
        }
        for (TaskEntity task : tasks.values()) {
            taskLeatherDeliveryService.refreshTaskLeatherFlag(task);
        }
        return withNamesAndTotals(requisition, lines);
    }

    // ─── Consultar vales (reimprimir / entregadas) ────────────────────────────

    @Transactional(readOnly = true)
    public LeatherRequisitionResponse get(Long id) throws ResourceNotFoundException {
        LeatherRequisitionEntity requisition = requisitionRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Requisición de cuero", id));
        return fromMovements(List.of(requisition)).get(0);
    }

    @Transactional(readOnly = true)
    public List<LeatherRequisitionResponse> list(LocalDate from, LocalDate to) {
        LocalDate end = to != null ? to : GuatemalaDateTime.today();
        LocalDate start = from != null ? from : end.minusDays(7);
        List<LeatherRequisitionEntity> found = requisitionRepository.findByCreatedAtBetweenOrderByIdDesc(
                start.atStartOfDay(), end.plusDays(1).atStartOfDay());
        return found.isEmpty() ? List.of() : fromMovements(found);
    }

    /** Arma los vales guardados desde sus salidas del kardex (las anuladas salen como ANULADA). */
    private List<LeatherRequisitionResponse> fromMovements(List<LeatherRequisitionEntity> requisitions) {
        List<Long> ids = requisitions.stream().map(LeatherRequisitionEntity::getId).toList();
        Map<Long, List<LeatherMovementEntity>> byRequisition = byIds(ids, movementRepository::findByRequisitionIdInOrderByIdAsc)
                .stream()
                .filter(m -> SALIDA.equals(m.getMovementType())
                        || (ANULADO.equals(m.getMovementType()) && m.getObservations() != null
                        && !m.getObservations().startsWith("ANULACIÓN")))
                .collect(Collectors.groupingBy(LeatherMovementEntity::getRequisitionId));

        Set<Long> itemIds = byRequisition.values().stream().flatMap(List::stream)
                .map(LeatherMovementEntity::getTaskItemId).filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, TaskItemEntity> items = new HashMap<>();
        taskItemRepository.findAllById(itemIds).forEach(i -> items.put(i.getId(), i));
        Map<Long, TaskEntity> tasks = new HashMap<>();
        taskRepository.findAllById(items.values().stream().map(TaskItemEntity::getTaskId)
                .filter(Objects::nonNull).collect(Collectors.toSet())).forEach(t -> tasks.put(t.getId(), t));

        List<LeatherRequisitionResponse> out = new ArrayList<>();
        for (LeatherRequisitionEntity requisition : requisitions) {
            List<LeatherRequisitionResponse.Line> lines = new ArrayList<>();
            for (LeatherMovementEntity m : byRequisition.getOrDefault(requisition.getId(), List.of())) {
                TaskItemEntity item = items.get(m.getTaskItemId());
                TaskEntity task = item == null ? null : tasks.get(item.getTaskId());
                lines.add(LeatherRequisitionResponse.Line.builder()
                        .movementId(m.getId())
                        .taskId(task != null ? task.getId() : null)
                        .taskCode(task != null ? task.getCode() : null)
                        .productionOrderCode(task != null ? task.getProductionOrderCode() : null)
                        .desk(task != null ? task.getDesk() : null)
                        .taskItemId(m.getTaskItemId())
                        .productCode(item != null ? item.getProductCode() : null)
                        .productName(item != null ? item.getProductName() : null)
                        .colorName(item != null ? item.getColorName() : null)
                        .quantity(item != null ? item.getQuantity() : null)
                        .materialId(m.getMaterialId())
                        .expectedFt2(m.getExpectedQuantity())
                        .deliveredFt2(m.getQuantity())
                        .note(motive(m.getObservations()))
                        .status(SALIDA.equals(m.getMovementType()) ? "ACTIVA" : "ANULADA")
                        .build());
            }
            out.add(withNamesAndTotals(requisition, lines));
        }
        return out;
    }

    private LeatherRequisitionResponse withNamesAndTotals(LeatherRequisitionEntity requisition,
                                                          List<LeatherRequisitionResponse.Line> lines) {
        Map<Long, MaterialEntity> materials = new HashMap<>();
        materialRepository.findAllById(lines.stream().map(LeatherRequisitionResponse.Line::getMaterialId)
                .filter(Objects::nonNull).collect(Collectors.toSet())).forEach(m -> materials.put(m.getId(), m));
        Map<Long, BigDecimal> totals = new LinkedHashMap<>();
        for (LeatherRequisitionResponse.Line line : lines) {
            MaterialEntity m = materials.get(line.getMaterialId());
            if (m != null) line.setMaterialName(m.getName());
            if ("ACTIVA".equals(line.getStatus()) && line.getMaterialId() != null && line.getDeliveredFt2() != null) {
                totals.merge(line.getMaterialId(), line.getDeliveredFt2(), BigDecimal::add);
            }
        }
        return LeatherRequisitionResponse.builder()
                .id(requisition.getId())
                .code(requisition.getCode())
                .receivedBy(requisition.getReceivedBy())
                .deliveredBy(requisition.getDeliveredBy())
                .observations(requisition.getObservations())
                .createdAt(requisition.getCreatedAt())
                .lines(lines)
                .totals(totals.entrySet().stream()
                        .map(e -> LeatherRequisitionResponse.Total.builder()
                                .materialId(e.getKey())
                                .materialName(materials.containsKey(e.getKey()) ? materials.get(e.getKey()).getName() : null)
                                .ft2(e.getValue())
                                .build())
                        .toList())
                .build();
    }

    // ─── Apoyo ────────────────────────────────────────────────────────────────

    /** El motivo del ajuste que se guardó en las observaciones de la salida. */
    private static String motive(String observations) {
        if (observations == null) return null;
        int at = observations.indexOf("· Motivo: ");
        if (at < 0) return null;
        String rest = observations.substring(at + "· Motivo: ".length());
        int end = rest.indexOf(" | ");
        return end < 0 ? rest : rest.substring(0, end);
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    private <T> List<T> byIds(Collection<Long> ids, Function<List<Long>, List<T>> query) {
        List<Long> distinct = ids == null ? List.of() : ids.stream().filter(Objects::nonNull).distinct().toList();
        List<T> out = new ArrayList<>();
        for (int i = 0; i < distinct.size(); i += CHUNK) {
            out.addAll(query.apply(distinct.subList(i, Math.min(i + CHUNK, distinct.size()))));
        }
        return out;
    }
}
