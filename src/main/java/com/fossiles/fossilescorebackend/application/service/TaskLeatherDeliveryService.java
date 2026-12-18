package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LeatherInventoryEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LeatherMovementEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.LeatherInventoryRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.LeatherMovementRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.SystemConfigRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.TaskItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.TaskRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;

/**
 * Entrega de cuero de los productos de una tarea. Es el único camino para marcarlo: el clic por producto,
 * la entrega de toda la tarea y «Cortar todo» pasan por aquí.
 *
 * <p>Con el interruptor {@value #CONFIG_PER_PRODUCT} apagado solo se mueven las banderas, igual que antes.
 * Encendido, marcar un producto descuenta su receta del kardex de cuero con una salida ligada al producto
 * (y a la OP de su línea, no a la de la tarea, por las consolidadas); desmarcarlo la anula y el cuero vuelve.
 */
@Service
@RequiredArgsConstructor
public class TaskLeatherDeliveryService {

    public static final String CONFIG_PER_PRODUCT = "produccion.cuero.kardex_por_producto";
    /** Encendido, el cuero de las tareas solo lo entrega Materiales por requisición; el troquel ya no lo entrega. */
    public static final String CONFIG_BY_MATERIALS = "produccion.cuero.entrega_por_materiales";
    public static final String PERM_DELIVER_LEATHER = "PRODUCCION.VISTA_MATERIALES.ENTREGAR_CUERO";
    public static final String MATERIALS_OWNS_MESSAGE = "El cuero de las tareas lo entrega Materiales por requisición "
            + "(Entrega de Materiales → Cuero por entregar).";
    private static final String SALIDA = "SALIDA";
    private static final String ANULADO = "ANULADO";

    private final SystemConfigRepository systemConfigRepository;
    private final LeatherMovementRepository movementRepository;
    private final LeatherInventoryRepository inventoryRepository;
    private final ProductRepository productRepository;
    private final ProductionOrderItemRepository productionOrderItemRepository;
    private final TaskRepository taskRepository;
    private final TaskItemRepository taskItemRepository;
    private final LeatherRequirementService leatherRequirementService;
    private final SecurityUtil securityUtil;
    private final LeatherAverageCostService averageCostService;

    public boolean perProductEnabled() {
        return flag(CONFIG_PER_PRODUCT);
    }

    /** Con el interruptor encendido, Armar el día, «Cortar todo» y Maquila ya no entregan cuero. */
    public boolean materialsOwnsLeather() {
        return flag(CONFIG_BY_MATERIALS);
    }

    /** Quien tiene el permiso de Materiales (o un rol ADMIN) puede entregar o devolver cuero de tareas. */
    @Transactional(readOnly = true)
    public boolean canHandleTaskLeather() {
        return securityUtil.getCurrentUser()
                .map(user -> user.getRoles() != null && user.getRoles().stream()
                        .filter(Objects::nonNull)
                        .anyMatch(role -> (role.getName() != null
                                && role.getName().toUpperCase(java.util.Locale.ROOT).contains("ADMIN"))
                                || (role.getPermissions() != null && role.getPermissions().stream()
                                        .anyMatch(p -> p != null && PERM_DELIVER_LEATHER.equals(p.getCode())))))
                .orElse(false);
    }

    /** Marcar o devolver cuero de una tarea fuera de la requisición: solo Materiales si el interruptor está encendido. */
    public void assertMayHandleTaskLeather() throws BusinessException {
        if (materialsOwnsLeather() && !canHandleTaskLeather()) {
            throw new BusinessException(MATERIALS_OWNS_MESSAGE);
        }
    }

    private boolean flag(String key) {
        return systemConfigRepository.findByConfigKey(key)
                .map(config -> "true".equalsIgnoreCase(String.valueOf(config.getConfigValue()).trim()))
                .orElse(false);
    }

    /** Marca el cuero del producto como entregado; con el interruptor, primero lo descuenta del kardex. */
    @Transactional(rollbackFor = Exception.class)
    public void deliver(TaskEntity task, TaskItemEntity item) throws BusinessException {
        if (perProductEnabled()) {
            discount(task, item);
        }
        if (!Boolean.TRUE.equals(item.getLeatherDelivered())) {
            item.setLeatherDelivered(true);
            item.setLeatherDeliveredAt(GuatemalaDateTime.now());
            taskItemRepository.save(item);
        }
    }

    /**
     * Desmarca el cuero del producto. Si tiene salida propia en el kardex se anula y el cuero vuelve al
     * inventario, aunque el interruptor se haya apagado después de entregarlo.
     */
    @Transactional(rollbackFor = Exception.class)
    public void revert(TaskEntity task, TaskItemEntity item) throws BusinessException {
        for (LeatherMovementEntity active : movementRepository.findByTaskItemIdAndMovementType(item.getId(), SALIDA)) {
            reverse(active, "Desmarcado en la tarea " + task.getCode());
        }
        item.setLeatherDelivered(false);
        item.setLeatherDeliveredAt(null);
        taskItemRepository.save(item);
    }

    // ─── Requisición de Materiales ────────────────────────────────────────────

    /**
     * Una línea del vale. {@code actualFt2} null = lo exacto de la receta; otra cantidad exige {@code reason}.
     * Sin receta, Materiales indica el cuero ({@code manualMaterialId}), los pies² y el motivo.
     */
    public record RequisitionLine(Long requisitionId, String requisitionCode, String receivedBy, String deliveredBy,
                                  BigDecimal actualFt2, String reason, Long manualMaterialId) {
    }

    /** Lo que salió por un producto: material, pies² de receta, pies² entregados y una nota si no hubo salida. */
    public record Delivered(Long materialId, BigDecimal expectedFt2, BigDecimal deliveredFt2, String note) {
    }

    /**
     * Entrega el cuero de un producto por requisición: siempre descuenta el kardex (con o sin el interruptor
     * por producto), deja la salida ligada al vale y marca el producto. Todo o nada lo maneja quien llama.
     * Un color combinado X/Y sin receta propia devuelve una salida por cada cuero; si se entrega otra cantidad,
     * se reparte en la misma proporción que la receta.
     */
    @Transactional(rollbackFor = Exception.class)
    public List<Delivered> deliverByRequisition(TaskEntity task, TaskItemEntity item, RequisitionLine line)
            throws BusinessException {
        if (Boolean.TRUE.equals(item.getLeatherDelivered()) || Boolean.TRUE.equals(task.getLeatherDelivered())
                || movementRepository.findFirstByTaskItemIdAndMovementType(item.getId(), SALIDA).isPresent()) {
            throw new BusinessException(describe(item) + " de la tarea " + task.getCode() + " ya tiene el cuero entregado.");
        }
        String reason = line.reason() == null ? null : line.reason().trim();
        boolean hasReason = reason != null && !reason.isEmpty();
        BigDecimal actual = line.actualFt2();
        if (actual != null && actual.signum() < 0) {
            throw new BusinessException("Los pies² de " + describe(item) + " no pueden ser negativos.");
        }
        List<Delivered> result = new ArrayList<>();
        var need = needOf(item);
        if (need == null || need.noneRequired()) {
            result.add(new Delivered(null, BigDecimal.ZERO, BigDecimal.ZERO, "No lleva cuero"));
        } else if (need.blocked()) {
            if (line.manualMaterialId() == null || actual == null || !hasReason) {
                throw new BusinessException(describe(item) + " no tiene receta de cuero: indique el cuero, los pies² "
                        + "entregados y el motivo.");
            }
            result.add(actual.signum() == 0
                    ? new Delivered(line.manualMaterialId(), null, BigDecimal.ZERO, "Sin cuero: " + reason)
                    : salida(task, item, line.manualMaterialId(), actual, null, line, reason));
        } else {
            BigDecimal expectedTotal = need.qtyFt2();
            BigDecimal qty = actual != null ? actual : expectedTotal;
            boolean differs = qty.compareTo(expectedTotal) != 0;
            if (differs && !hasReason) {
                throw new BusinessException("Para " + describe(item) + " la receta pide " + expectedTotal
                        + " ft² y se entregan " + qty + ": indique el motivo.");
            }
            Long orderId = lineOrderId(task, item);
            List<LeatherRequirementService.Part> parts = need.parts();
            BigDecimal assigned = BigDecimal.ZERO;
            for (int i = 0; i < parts.size(); i++) {
                LeatherRequirementService.Part part = parts.get(i);
                // Lo entregado se reparte como la receta; el último cuero se lleva el redondeo.
                BigDecimal partQty = i == parts.size() - 1 ? qty.subtract(assigned)
                        : qty.multiply(part.qtyFt2()).divide(expectedTotal, 3, RoundingMode.HALF_UP);
                assigned = assigned.add(partQty);
                if (orderId != null && hasOrderDelivery(orderId, part.materialId())) {
                    result.add(new Delivered(part.materialId(), part.qtyFt2(), BigDecimal.ZERO,
                            "Cubierto por la entrega por OP del kardex"));
                } else if (partQty.signum() == 0) {
                    result.add(new Delivered(part.materialId(), part.qtyFt2(), BigDecimal.ZERO, "Sin cuero: " + reason));
                } else {
                    result.add(salida(task, item, part.materialId(), partQty, part.qtyFt2(), line,
                            differs ? reason : null));
                }
            }
        }
        item.setLeatherDelivered(true);
        item.setLeatherDeliveredAt(GuatemalaDateTime.now());
        taskItemRepository.save(item);
        return result;
    }

    private Delivered salida(TaskEntity task, TaskItemEntity item, Long materialId, BigDecimal qty, BigDecimal expected,
                             RequisitionLine line, String reason) throws BusinessException {
        LeatherInventoryEntity inventory = inventoryRepository.findByMaterialIdForUpdate(materialId)
                .orElseThrow(() -> new BusinessException("El material elegido para " + describe(item)
                        + " no está en el inventario de cuero."));
        if (inventory.getQuantityAvailable().compareTo(qty) < 0) {
            throw new BusinessException("Cuero insuficiente para " + describe(item) + " (tarea " + task.getCode()
                    + "): se necesitan " + qty + " ft² y hay " + inventory.getQuantityAvailable() + " ft² en el kardex.");
        }
        BigDecimal stamped = LeatherAverageCostService.stamp(inventory.getAvgCost());
        inventory.setQuantityAvailable(inventory.getQuantityAvailable().subtract(qty));
        inventory.setTotalDelivered(inventory.getTotalDelivered().add(qty));
        inventoryRepository.save(inventory);
        String obs = "Requisición " + line.requisitionCode() + ": tarea " + task.getCode() + ", " + describe(item)
                + " (" + nz(item.getQuantity()) + " u.)" + (reason != null ? " · Motivo: " + reason : "");
        movementRepository.save(LeatherMovementEntity.builder()
                .movementType(SALIDA)
                .materialId(materialId)
                .quantity(qty)
                .unitCost(stamped)
                .totalCost(stamped == null ? null : stamped.multiply(qty).setScale(2, RoundingMode.HALF_UP))
                .expectedQuantity(expected)
                .movementDate(GuatemalaDateTime.today())
                .productionOrderId(lineOrderId(task, item))
                .taskItemId(item.getId())
                .requisitionId(line.requisitionId())
                .deliveredBy(line.deliveredBy())
                .receivedBy(line.receivedBy())
                .observations(obs.length() > 500 ? obs.substring(0, 500) : obs)
                .balanceAfter(inventory.getQuantityAvailable())
                .createdBy(securityUtil.getCurrentUserId())
                .build());
        return new Delivered(materialId, expected, qty, null);
    }

    /** La bandera de la tarea pasa a ser el Y de sus productos (tras una requisición). */
    @Transactional(rollbackFor = Exception.class)
    public void refreshTaskLeatherFlag(TaskEntity task) {
        refreshTaskFlag(task, false);
    }

    private void discount(TaskEntity task, TaskItemEntity item) throws BusinessException {
        // Ya entregado con la bandera de antes del interruptor: no se descuenta otra vez.
        if (Boolean.TRUE.equals(item.getLeatherDelivered())) {
            return;
        }
        var need = needOf(item);
        if (need == null || need.noneRequired()) {
            return;
        }
        if (need.blocked()) {
            throw new BusinessException(need.reason() + " (" + describe(item) + "). Complete la receta o registre "
                    + "la entrega de cuero por orden en el kardex.");
        }
        Long orderId = lineOrderId(task, item);
        // Cuero con salida propia activa (p. ej. la otra mitad de un combinado tras anular una): no se repite.
        Set<Long> alreadyOut = new HashSet<>();
        for (LeatherMovementEntity m : movementRepository.findByTaskItemIdAndMovementType(item.getId(), SALIDA)) {
            alreadyOut.add(m.getMaterialId());
        }
        for (LeatherRequirementService.Part part : need.parts()) {
            if (alreadyOut.contains(part.materialId())) {
                continue;
            }
            // La bodega ya entregó ese cuero a la OP desde el kardex: el producto queda cubierto sin otra salida.
            if (orderId != null && hasOrderDelivery(orderId, part.materialId())) {
                continue;
            }
            LeatherInventoryEntity inventory = inventoryRepository.findByMaterialIdForUpdate(part.materialId())
                    .orElseThrow(() -> new BusinessException("No hay inventario del cuero que pide la receta de "
                            + describe(item) + "."));
            if (inventory.getQuantityAvailable().compareTo(part.qtyFt2()) < 0) {
                throw new BusinessException("Cuero insuficiente para " + describe(item) + ": se necesitan "
                        + part.qtyFt2() + " ft² y hay " + inventory.getQuantityAvailable() + " ft² en el kardex.");
            }
            BigDecimal stamped = LeatherAverageCostService.stamp(inventory.getAvgCost());
            inventory.setQuantityAvailable(inventory.getQuantityAvailable().subtract(part.qtyFt2()));
            inventory.setTotalDelivered(inventory.getTotalDelivered().add(part.qtyFt2()));
            inventoryRepository.save(inventory);
            movementRepository.save(LeatherMovementEntity.builder()
                    .movementType(SALIDA)
                    .materialId(part.materialId())
                    .quantity(part.qtyFt2())
                    .unitCost(stamped)
                    .totalCost(stamped == null ? null
                            : stamped.multiply(part.qtyFt2()).setScale(2, RoundingMode.HALF_UP))
                    .movementDate(GuatemalaDateTime.today())
                    .productionOrderId(orderId)
                    .taskItemId(item.getId())
                    .observations("Entrega por producto: tarea " + task.getCode() + ", " + describe(item)
                            + " (" + nz(item.getQuantity()) + " u.)")
                    .balanceAfter(inventory.getQuantityAvailable())
                    .createdBy(securityUtil.getCurrentUserId())
                    .build());
        }
    }

    private void reverse(LeatherMovementEntity active, String reason) throws BusinessException {
        LeatherMovementEntity original = movementRepository.findByIdForUpdate(active.getId()).orElse(null);
        if (original == null || !SALIDA.equals(original.getMovementType())) {
            return;
        }
        LeatherInventoryEntity inventory = inventoryRepository.findByMaterialIdForUpdate(original.getMaterialId())
                .orElseThrow(() -> new BusinessException("No hay inventario para devolver el cuero."));
        BigDecimal qtyBefore = inventory.getQuantityAvailable();
        BigDecimal stamped = original.getUnitCost();
        inventory.setQuantityAvailable(qtyBefore.add(original.getQuantity()));
        inventory.setTotalDelivered(inventory.getTotalDelivered().subtract(original.getQuantity()));
        inventoryRepository.save(inventory);
        original.setMovementType(ANULADO);
        original.setObservations(append(original.getObservations(), "ANULADO: " + reason));
        movementRepository.saveAndFlush(original);
        LeatherMovementEntity reversal = movementRepository.save(LeatherMovementEntity.builder()
                .movementType(ANULADO)
                .materialId(original.getMaterialId())
                .quantity(original.getQuantity())
                .unitCost(stamped)
                .movementDate(GuatemalaDateTime.today())
                .productionOrderId(original.getProductionOrderId())
                .taskItemId(original.getTaskItemId())
                .observations("ANULACIÓN de movimiento #" + original.getId() + " — " + reason)
                .balanceAfter(inventory.getQuantityAvailable())
                .createdBy(securityUtil.getCurrentUserId())
                .build());
        averageCostService.recordDeliveryCancel(inventory, qtyBefore, original.getQuantity(), stamped, reversal.getId());
    }

    // ─── Entrega por orden desde el kardex (solo con el interruptor) ──────────

    /**
     * Antes de registrar una entrega por orden: si ya salió cuero de ese material por producto para la OP,
     * la entrega no puede pasar de lo que les falta a los productos aún sin cuero.
     */
    public void assertOrderDeliveryFits(Long orderId, Long materialId, BigDecimal quantity) throws BusinessException {
        if (orderId == null || materialId == null || quantity == null) {
            return;
        }
        boolean byProduct = movementRepository.findByProductionOrderIdOrderByCreatedAtDesc(orderId).stream()
                .anyMatch(m -> SALIDA.equals(m.getMovementType()) && m.getTaskItemId() != null
                        && materialId.equals(m.getMaterialId()));
        if (!byProduct) {
            return;
        }
        BigDecimal pending = BigDecimal.ZERO;
        Map<Long, TaskEntity> tasks = new LinkedHashMap<>();
        for (TaskItemEntity item : orderItems(orderId)) {
            if (Boolean.TRUE.equals(item.getLeatherDelivered())) continue;
            // Las canceladas no esperan cuero; con la bandera de la tarea el producto ya puede troquelarse.
            TaskEntity task = tasks.computeIfAbsent(item.getTaskId(), id -> taskRepository.findById(id).orElse(null));
            if (task == null || "CANCELLED".equals(task.getStatus()) || Boolean.TRUE.equals(task.getLeatherDelivered())) continue;
            var need = needOf(item);
            if (need != null && !need.blocked() && need.usesMaterial(materialId)) {
                pending = pending.add(need.qtyOf(materialId));
            }
        }
        if (quantity.compareTo(pending) > 0) {
            throw new BusinessException("Parte de este cuero ya salió por producto para la orden; a los productos "
                    + "que siguen sin cuero les faltan " + pending + " ft². Registre como máximo esa cantidad.");
        }
    }

    /**
     * Tras una entrega por orden abre los productos de esa OP (estén en la tarea que estén) que usan ese cuero,
     * los que no necesitan cuero y los que no tienen receta, que de otro modo no tendrían cómo abrirse.
     */
    @Transactional(rollbackFor = Exception.class)
    public void openOrderItems(Long orderId, Long materialId) {
        if (orderId == null) {
            return;
        }
        Map<Long, TaskEntity> touched = new LinkedHashMap<>();
        for (TaskItemEntity item : orderItems(orderId)) {
            if (Boolean.TRUE.equals(item.getLeatherDelivered())) continue;
            TaskEntity task = touched.computeIfAbsent(item.getTaskId(),
                    id -> taskRepository.findById(id).orElse(null));
            if (task == null || "CANCELLED".equals(task.getStatus()) || Boolean.TRUE.equals(task.getLeatherDelivered())) continue;
            var need = needOf(item);
            // Lleva otro cuero que la OP aún no recibe (en un combinado, cualquiera de los dos).
            boolean otherLeather = need != null && !need.blocked() && !need.noneRequired()
                    && need.parts().stream().anyMatch(part -> !Objects.equals(part.materialId(), materialId)
                            && !hasOrderDelivery(orderId, part.materialId()));
            if (otherLeather) continue;
            item.setLeatherDelivered(true);
            item.setLeatherDeliveredAt(GuatemalaDateTime.now());
            taskItemRepository.save(item);
        }
        for (TaskEntity task : touched.values()) {
            if (task != null) refreshTaskFlag(task, false);
        }
    }

    // ─── Anulación desde el kardex de una salida por producto ─────────────────

    /** Una salida por producto solo se anula mientras ese producto no se haya troquelado ni empezado. */
    public void assertCanCancel(LeatherMovementEntity movement) throws BusinessException {
        if (movement.getTaskItemId() == null || !SALIDA.equals(movement.getMovementType())) {
            return;
        }
        TaskItemEntity item = taskItemRepository.findById(movement.getTaskItemId()).orElse(null);
        TaskEntity task = item == null ? null : taskRepository.findById(item.getTaskId()).orElse(null);
        if (item == null || task == null) {
            return;
        }
        if (Boolean.TRUE.equals(item.getDieCutReady()) || Boolean.TRUE.equals(task.getMaterialsDelivered())
                || "IN_PROGRESS".equals(task.getStatus()) || "COMPLETED".equals(task.getStatus())) {
            throw new BusinessException("No se puede anular: " + describe(item) + " de la tarea " + task.getCode()
                    + " ya se troqueló o avanzó en producción.");
        }
    }

    /** Tras anular una salida por producto, el producto vuelve a quedar sin cuero. */
    @Transactional(rollbackFor = Exception.class)
    public void afterCancel(LeatherMovementEntity movement) {
        if (movement.getTaskItemId() == null) {
            return;
        }
        taskItemRepository.findById(movement.getTaskItemId()).ifPresent(item -> {
            item.setLeatherDelivered(false);
            item.setLeatherDeliveredAt(null);
            taskItemRepository.save(item);
            taskRepository.findById(item.getTaskId()).ifPresent(task -> refreshTaskFlag(task, true));
        });
    }

    /** Productos con salida de cuero activa: borrarlos dejaría ese cuero fuera del inventario sin dueño. */
    public boolean hasActiveDeliveries(Collection<Long> taskItemIds) {
        return taskItemIds != null && !taskItemIds.isEmpty()
                && movementRepository.existsByTaskItemIdInAndMovementType(taskItemIds, SALIDA);
    }

    // ─── Apoyo ────────────────────────────────────────────────────────────────

    /** Líneas propias de la OP en cualquier tarea, más los productos sin línea de las tareas de esa OP. */
    private List<TaskItemEntity> orderItems(Long orderId) {
        List<TaskItemEntity> result = new ArrayList<>(taskItemRepository.findBaseLineItemsByProductionOrderId(orderId));
        for (TaskEntity task : taskRepository.findByProductionOrderId(orderId)) {
            for (TaskItemEntity item : taskItemRepository.findByTaskId(task.getId())) {
                if (item.getProductionOrderItemId() == null && !Boolean.TRUE.equals(item.getDaySaleExtra())) {
                    result.add(item);
                }
            }
        }
        return result;
    }

    private LeatherRequirementService.LeatherNeed needOf(TaskItemEntity item) {
        if (item.getProductId() == null) {
            return null;
        }
        var product = productRepository.findById(item.getProductId()).orElse(null);
        return product == null ? null : leatherRequirementService.resolveNeed(product, item.getColorId(), nz(item.getQuantity()));
    }

    private Long lineOrderId(TaskEntity task, TaskItemEntity item) {
        if (item.getProductionOrderItemId() != null) {
            var line = productionOrderItemRepository.findById(item.getProductionOrderItemId()).orElse(null);
            if (line != null) {
                return line.getProductionOrderId();
            }
        }
        return task.getProductionOrderId();
    }

    private boolean hasOrderDelivery(Long orderId, Long materialId) {
        return movementRepository.findByProductionOrderIdOrderByCreatedAtDesc(orderId).stream()
                .anyMatch(m -> SALIDA.equals(m.getMovementType()) && m.getTaskItemId() == null
                        && Objects.equals(m.getMaterialId(), materialId));
    }

    /** La bandera de la tarea es el Y de sus productos; abrir productos nunca la baja, anular sí. */
    private void refreshTaskFlag(TaskEntity task, boolean allowDowngrade) {
        List<TaskItemEntity> items = taskItemRepository.findByTaskId(task.getId());
        if (items.isEmpty()) {
            return;
        }
        boolean all = items.stream().allMatch(i -> Boolean.TRUE.equals(i.getLeatherDelivered()));
        if (all != Boolean.TRUE.equals(task.getLeatherDelivered()) && (all || allowDowngrade)) {
            task.setLeatherDelivered(all);
            task.setLeatherDeliveredAt(all ? GuatemalaDateTime.now() : null);
            taskRepository.save(task);
        }
    }

    private static String describe(TaskItemEntity item) {
        String code = item.getProductCode() == null ? "" : item.getProductCode().trim();
        String color = item.getColorName() == null ? "" : item.getColorName().trim();
        String label = code.isEmpty() ? "el producto" : code;
        return color.isEmpty() ? label : label + " " + color;
    }

    private static String append(String base, String extra) {
        return base == null || base.isBlank() ? extra : base + " | " + extra;
    }

    private static int nz(Integer value) {
        return value == null ? 0 : value;
    }
}
