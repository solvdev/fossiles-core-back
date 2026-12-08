package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.request.LeatherMovementRequest;
import com.fossiles.fossilescorebackend.application.dto.response.LeatherInventoryResponse;
import com.fossiles.fossilescorebackend.application.dto.response.LeatherMovementResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.*;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.*;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class LeatherInventoryService {

    private final LeatherInventoryRepository inventoryRepository;
    private final LeatherMovementRepository movementRepository;
    private final MaterialRepository materialRepository;
    private final SupplierRepository supplierRepository;
    private final ProductionOrderRepository productionOrderRepository;
    private final ProductRepository productRepository;
    private final TaskRepository taskRepository;
    private final SecurityUtil securityUtil;
    private final ProductionAutoPlannerService productionAutoPlannerService;
    private final TaskLeatherDeliveryService taskLeatherDeliveryService;
    private final LeatherAverageCostService averageCostService;

    // ─── Inventario ──────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<LeatherInventoryResponse> getAllInventory() {
        List<LeatherInventoryEntity> all = inventoryRepository.findAll();
        List<Long> ids = all.stream().map(LeatherInventoryEntity::getMaterialId).toList();
        Map<Long, MaterialEntity> materials = materialsById(ids);
        Map<Long, LocalDate> receipts = lastReceiptDates(ids);
        return all.stream().map(e -> toInventoryResponse(e, materials.get(e.getMaterialId()), receipts.get(e.getMaterialId()))).toList();
    }

    @Transactional(readOnly = true)
    public LeatherInventoryResponse getInventoryByMaterial(Long materialId) throws ResourceNotFoundException {
        LeatherInventoryEntity inv = inventoryRepository.findByMaterialId(materialId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "No hay inventario de cuero para material id: " + materialId));
        return toInventoryResponse(inv, null, lastReceiptDates(List.of(materialId)).get(materialId));
    }

    // ─── Movimientos ─────────────────────────────────────────────────

    public List<LeatherMovementResponse> getAllMovements() {
        return toMovementResponses(movementRepository.findAllByOrderByCreatedAtDesc());
    }

    public List<LeatherMovementResponse> getMovementsByMaterial(Long materialId) {
        return toMovementResponses(movementRepository.findByMaterialIdOrderByCreatedAtDesc(materialId));
    }

    public List<LeatherMovementResponse> getMovementsByDateRange(LocalDate from, LocalDate to) {
        return toMovementResponses(movementRepository.findByMovementDateBetweenOrderByCreatedAtDesc(from, to));
    }

    /**
     * Kardex: movimientos de un material en un rango de fechas, ordenados cronológicamente.
     */
    public List<LeatherMovementResponse> getKardex(Long materialId, LocalDate from, LocalDate to) {
        return toMovementResponses(movementRepository.findByMaterialIdAndMovementDateBetweenOrderByMovementDateAscCreatedAtAsc(
                materialId, from, to));
    }

    public List<LeatherMovementResponse> getMovementsByProductionOrder(Long productionOrderId) {
        return toMovementResponses(movementRepository.findByProductionOrderIdOrderByCreatedAtDesc(productionOrderId));
    }

    // ─── Inicializar inventario faltante ────────────────────────────

    @Transactional
    public int initializeMissingLeatherInventory() {
        List<MaterialEntity> allMaterials = materialRepository.findAll();
        Set<Long> existing = inventoryRepository.findAll().stream()
                .map(LeatherInventoryEntity::getMaterialId).filter(Objects::nonNull).collect(Collectors.toSet());
        int created = 0;
        for (MaterialEntity mat : allMaterials) {
            String n = (mat.getName() != null ? mat.getName() : "").toLowerCase();
            String s = (mat.getSku() != null ? mat.getSku() : "").toLowerCase();
            boolean isLeather = n.contains("cuero") || n.contains("piel") || n.contains("leather")
                    || s.contains("cue") || s.contains("piel");
            if (!isLeather) continue;

            if (!existing.contains(mat.getId())) {
                LeatherInventoryEntity inv = new LeatherInventoryEntity();
                inv.setMaterialId(mat.getId());
                inventoryRepository.save(inv);
                created++;
            }
        }
        return created;
    }

    // ─── Recepción (ENTRADA) ─────────────────────────────────────────

    @Transactional
    public LeatherMovementResponse createReception(LeatherMovementRequest req) throws BusinessException, ResourceNotFoundException {
        validateReception(req);

        materialRepository.findById(req.getMaterialId())
                .orElseThrow(() -> new ResourceNotFoundException("Material no encontrado: " + req.getMaterialId()));

        LeatherInventoryEntity inventory = averageCostService.lockOrCreate(req.getMaterialId());
        LeatherAverageCostService.Inbound inbound = averageCostService.quoteInbound(
                inventory.getQuantityAvailable(), inventory.getAvgCost(), req.getQuantity(), req.getUnitCost());
        BigDecimal storedCost = inbound.landed().setScale(4, RoundingMode.HALF_UP);

        LeatherMovementEntity movement = movementRepository.save(LeatherMovementEntity.builder()
                .movementType("ENTRADA")
                .materialId(req.getMaterialId())
                .quantity(req.getQuantity())
                .unitCost(storedCost)
                .totalCost(storedCost.multiply(req.getQuantity()).setScale(2, RoundingMode.HALF_UP))
                .movementDate(req.getMovementDate() != null ? req.getMovementDate() : LocalDate.now())
                .supplierId(req.getSupplierId())
                .purchaseDocument(req.getPurchaseDocument())
                .deliveredBy(req.getDeliveredBy())
                .receivedBy(req.getReceivedBy())
                .observations(req.getObservations())
                .balanceAfter(inbound.qtyAfter())
                .createdBy(securityUtil.getCurrentUserId())
                .build());
        averageCostService.commitReception(inventory, inbound, req.getQuantity(), movement.getId());
        return toMovementResponse(movement);
    }

    // ─── Entrega a Producción (SALIDA) ───────────────────────────────

    @Transactional(rollbackFor = Exception.class)
    public LeatherMovementResponse createDelivery(LeatherMovementRequest req) throws BusinessException, ResourceNotFoundException {
        validateDelivery(req);

        MaterialEntity material = materialRepository.findById(req.getMaterialId())
                .orElseThrow(() -> new ResourceNotFoundException("Material no encontrado: " + req.getMaterialId()));

        LeatherInventoryEntity inventory = inventoryRepository.findByMaterialIdForUpdate(req.getMaterialId())
                .orElseThrow(() -> new BusinessException(
                        "No hay inventario de cuero para: " + material.getName()));

        // Validar stock suficiente
        if (inventory.getQuantityAvailable().compareTo(req.getQuantity()) < 0) {
            throw new BusinessException(
                    "Stock insuficiente de " + material.getName() +
                    ". Disponible: " + inventory.getQuantityAvailable() +
                    ", Solicitado: " + req.getQuantity());
        }

        // Validar que la orden de producción existe
        if (req.getProductionOrderId() != null) {
            productionOrderRepository.findById(req.getProductionOrderId())
                    .orElseThrow(() -> new ResourceNotFoundException(
                            "Orden de producción no encontrada: " + req.getProductionOrderId()));
        }
        if (req.getProductionOrderId() != null && taskLeatherDeliveryService.materialsOwnsLeather()
                && taskRepository.findByProductionOrderId(req.getProductionOrderId()).stream()
                        .anyMatch(t -> !"CANCELLED".equals(t.getStatus()))) {
            throw new BusinessException("Esta orden ya tiene tareas. " + TaskLeatherDeliveryService.MATERIALS_OWNS_MESSAGE);
        }
        boolean perProduct = taskLeatherDeliveryService.perProductEnabled();
        if (perProduct) {
            taskLeatherDeliveryService.assertOrderDeliveryFits(req.getProductionOrderId(), req.getMaterialId(), req.getQuantity());
        }

        // La salida se lleva el promedio vigente y no lo mueve. En cero se conserva el último promedio.
        BigDecimal stamped = LeatherAverageCostService.stamp(inventory.getAvgCost());
        inventory.setQuantityAvailable(inventory.getQuantityAvailable().subtract(req.getQuantity()));
        inventory.setTotalDelivered(inventory.getTotalDelivered().add(req.getQuantity()));
        inventoryRepository.save(inventory);

        LeatherMovementEntity movement = LeatherMovementEntity.builder()
                .movementType("SALIDA")
                .materialId(req.getMaterialId())
                .quantity(req.getQuantity())
                .unitCost(stamped)
                .totalCost(stamped == null ? null : stamped.multiply(req.getQuantity()).setScale(2, RoundingMode.HALF_UP))
                .movementDate(req.getMovementDate() != null ? req.getMovementDate() : LocalDate.now())
                .productionOrderId(req.getProductionOrderId())
                .deliveredBy(req.getDeliveredBy())
                .receivedBy(req.getReceivedBy())
                .observations(buildDeliveryObservations(req.getObservations(), req.getDeliveryProducts(), req.getProductionOrderId()))
                .balanceAfter(inventory.getQuantityAvailable())
                .createdBy(securityUtil.getCurrentUserId())
                .build();

        LeatherMovementEntity savedMovement = movementRepository.save(movement);

        // Compuerta: sin cuero por producto, la entrega abre todas las tareas de la OP (como siempre);
        // con él, solo los productos de esa OP que usan este cuero, estén en la tarea que estén.
        if (perProduct) {
            taskLeatherDeliveryService.openOrderItems(req.getProductionOrderId(), req.getMaterialId());
        } else {
            markLeatherDeliveredForProductionOrder(req.getProductionOrderId());
        }
        productionAutoPlannerService.planAllQuietly();

        return toMovementResponse(savedMovement);
    }

    // ─── Editar movimiento (solo datos descriptivos) ───────────────

    @Transactional
    public LeatherMovementResponse updateMovement(Long id, LeatherMovementRequest req) throws ResourceNotFoundException, BusinessException {
        LeatherMovementEntity mov = movementRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Movimiento no encontrado: " + id));

        if ("ANULADO".equals(mov.getMovementType())) {
            throw new BusinessException("No se puede editar un movimiento anulado.");
        }

        if ("ENTRADA".equals(mov.getMovementType())) {
            boolean qtyChange = req.getQuantity() != null && req.getQuantity().compareTo(mov.getQuantity()) != 0;
            boolean costChange = req.getUnitCost() != null
                    && (mov.getUnitCost() == null || req.getUnitCost().compareTo(mov.getUnitCost()) != 0);
            if (qtyChange || costChange) {
                BigDecimal newQty = req.getQuantity() != null ? req.getQuantity() : mov.getQuantity();
                BigDecimal newCost = req.getUnitCost() != null ? req.getUnitCost() : mov.getUnitCost();
                if (newQty == null || newQty.signum() <= 0) {
                    throw new BusinessException("La cantidad debe ser mayor a 0.");
                }
                if (newCost == null || newCost.signum() <= 0) {
                    throw new BusinessException(UNIT_COST_REQUIRED);
                }
                averageCostService.repriceLatestReception(mov, newQty, newCost);
            }
        }
        // En una SALIDA el unit_cost estampado y la cantidad no se editan por aquí.

        if (req.getDeliveredBy() != null) mov.setDeliveredBy(req.getDeliveredBy());
        if (req.getReceivedBy() != null) mov.setReceivedBy(req.getReceivedBy());
        if (req.getObservations() != null) mov.setObservations(req.getObservations());
        if (req.getPurchaseDocument() != null) mov.setPurchaseDocument(req.getPurchaseDocument());
        if (req.getSupplierId() != null) mov.setSupplierId(req.getSupplierId());
        if (req.getMovementDate() != null) mov.setMovementDate(req.getMovementDate());

        return toMovementResponse(movementRepository.save(mov));
    }

    // ─── Anular movimiento (reversa) ─────────────────────────────

    @Transactional(rollbackFor = Exception.class)
    public LeatherMovementResponse cancelMovement(Long id, String reason) throws ResourceNotFoundException, BusinessException {
        // El bloqueo evita que esta anulación y la reversa desde el producto devuelvan el cuero dos veces.
        LeatherMovementEntity original = movementRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new ResourceNotFoundException("Movimiento no encontrado: " + id));

        if ("ANULADO".equals(original.getMovementType())) {
            throw new BusinessException("Este movimiento ya fue anulado.");
        }
        taskLeatherDeliveryService.assertCanCancel(original);

        LeatherInventoryEntity inventory = inventoryRepository.findByMaterialIdForUpdate(original.getMaterialId())
                .orElseThrow(() -> new BusinessException("No se encontró inventario para este material."));

        BigDecimal qtyBeforeCancel = inventory.getQuantityAvailable();
        String originalType = original.getMovementType();
        if ("ENTRADA".equals(originalType)) {
            // Si hay algo posterior, revertLatestReception lo rechaza. La existencia puede quedar
            // negativa: es el saldo de antes de esta entrada.
            averageCostService.revertLatestReception(original);
            inventory.setQuantityAvailable(inventory.getQuantityAvailable().subtract(original.getQuantity()));
            inventory.setTotalReceived(inventory.getTotalReceived().subtract(original.getQuantity()));
        } else if ("SALIDA".equals(originalType)) {
            inventory.setQuantityAvailable(inventory.getQuantityAvailable().add(original.getQuantity()));
            inventory.setTotalDelivered(inventory.getTotalDelivered().subtract(original.getQuantity()));
        }
        inventoryRepository.save(inventory);

        // Crear movimiento de anulación (reversa)
        LeatherMovementEntity reversal = LeatherMovementEntity.builder()
                .movementType("ANULADO")
                .materialId(original.getMaterialId())
                .quantity(original.getQuantity())
                .unitCost(original.getUnitCost())
                .movementDate(LocalDate.now())
                .supplierId(original.getSupplierId())
                .purchaseDocument(original.getPurchaseDocument())
                .productionOrderId(original.getProductionOrderId())
                .taskItemId(original.getTaskItemId())
                .deliveredBy(original.getDeliveredBy())
                .receivedBy(original.getReceivedBy())
                .observations("ANULACIÓN de movimiento #" + id
                        + (reason != null && !reason.isBlank() ? " — Motivo: " + reason : "")
                        + " | Original: " + original.getMovementType() + " " + original.getQuantity() + " ft²")
                .balanceAfter(inventory.getQuantityAvailable())
                .createdBy(securityUtil.getCurrentUserId())
                .build();
        LeatherMovementEntity savedReversal = movementRepository.save(reversal);
        if ("SALIDA".equals(originalType)) {
            averageCostService.recordDeliveryCancel(inventory, qtyBeforeCancel, original.getQuantity(),
                    original.getUnitCost(), savedReversal.getId());
        }

        // Marcar el original como anulado
        original.setMovementType("ANULADO");
        original.setObservations((original.getObservations() != null ? original.getObservations() + " | " : "")
                + "ANULADO" + (reason != null && !reason.isBlank() ? ": " + reason : ""));
        movementRepository.save(original);
        // Una salida por producto anulada deja a ese producto otra vez sin cuero.
        taskLeatherDeliveryService.afterCancel(original);

        return toMovementResponse(reversal);
    }

    // ─── Validaciones ────────────────────────────────────────────────

    static final String UNIT_COST_REQUIRED = "El costo unitario es obligatorio y debe ser mayor a 0. "
            + "Indique el costo puesto del pie², sin IVA, con flete y DAI.";

    private void validateReception(LeatherMovementRequest req) throws BusinessException {
        if (req.getMaterialId() == null)
            throw new BusinessException("Debe seleccionar un tipo de cuero.");
        if (req.getQuantity() == null || req.getQuantity().compareTo(BigDecimal.ZERO) <= 0)
            throw new BusinessException("La cantidad debe ser mayor a 0.");
        if (req.getUnitCost() == null || req.getUnitCost().signum() <= 0)
            throw new BusinessException(UNIT_COST_REQUIRED);
        if (req.getDeliveredBy() == null || req.getDeliveredBy().isBlank())
            throw new BusinessException("Debe indicar quién entrega el cuero.");
        if (req.getReceivedBy() == null || req.getReceivedBy().isBlank())
            throw new BusinessException("Debe indicar quién recibe el cuero.");
    }

    private void validateDelivery(LeatherMovementRequest req) throws BusinessException {
        if (req.getMaterialId() == null)
            throw new BusinessException("Debe seleccionar un tipo de cuero.");
        if (req.getQuantity() == null || req.getQuantity().compareTo(BigDecimal.ZERO) <= 0)
            throw new BusinessException("La cantidad debe ser mayor a 0.");
        if (req.getDeliveredBy() == null || req.getDeliveredBy().isBlank())
            throw new BusinessException("Debe indicar quién entrega el cuero.");
        if (req.getReceivedBy() == null || req.getReceivedBy().isBlank())
            throw new BusinessException("Debe indicar quién recibe el cuero.");

        if (req.getProductionOrderId() == null) {
            if (req.getDeliveryProducts() == null || req.getDeliveryProducts().isEmpty()) {
                throw new BusinessException("Para entrega sin orden de producción debe seleccionar al menos un producto destino.");
            }
        }

        if (req.getDeliveryProducts() != null && !req.getDeliveryProducts().isEmpty()) {
            for (LeatherMovementRequest.DeliveryProductItem item : req.getDeliveryProducts()) {
                if (item == null) {
                    throw new BusinessException("Detalle de productos inválido en entrega de cuero.");
                }
                if (item.getProductId() == null) {
                    throw new BusinessException("Cada detalle de entrega debe indicar producto.");
                }
                productRepository.findById(item.getProductId())
                        .orElseThrow(() -> new BusinessException("Producto no encontrado en detalle de entrega: " + item.getProductId()));

                if (item.getProductQuantity() == null || item.getProductQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                    throw new BusinessException("La cantidad de producto en detalle debe ser mayor a 0.");
                }
                if (item.getLeatherQuantity() == null || item.getLeatherQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                    throw new BusinessException("La cantidad de cuero por detalle debe ser mayor a 0.");
                }
            }
        }
    }

    private String buildDeliveryObservations(
            String baseObservations,
            List<LeatherMovementRequest.DeliveryProductItem> deliveryProducts,
            Long productionOrderId) {
        StringBuilder details = new StringBuilder();

        if (deliveryProducts != null && !deliveryProducts.isEmpty()) {
            details.append("Detalle productos: ");
            for (int i = 0; i < deliveryProducts.size(); i++) {
                LeatherMovementRequest.DeliveryProductItem item = deliveryProducts.get(i);
                if (item == null) continue;
                if (i > 0) details.append(" | ");

                String productName = item.getProductName();
                if (productName == null || productName.isBlank()) {
                    productName = productRepository.findById(item.getProductId())
                            .map(p -> p.getName() != null && !p.getName().isBlank() ? p.getName() : p.getCode())
                            .orElse("Producto #" + item.getProductId());
                }
                details.append(productName)
                        .append(" (cant: ").append(item.getProductQuantity())
                        .append(", cuero: ").append(item.getLeatherQuantity()).append(" ft²)");
            }
        }

        if (productionOrderId == null) {
            if (details.length() > 0) {
                details.insert(0, "Entrega sin OP. ");
            } else {
                details.append("Entrega sin OP.");
            }
        }

        if (baseObservations == null || baseObservations.isBlank()) {
            return details.length() > 0 ? details.toString() : null;
        }

        if (details.length() == 0) {
            return baseObservations;
        }
        return baseObservations + " | " + details;
    }

    private void markLeatherDeliveredForProductionOrder(Long productionOrderId) {
        if (productionOrderId == null) return;

        LocalDateTime now = LocalDateTime.now();
        List<TaskEntity> tasks = taskRepository.findByProductionOrderId(productionOrderId);
        for (TaskEntity task : tasks) {
            if ("CANCELLED".equals(task.getStatus())) continue;
            if (!Boolean.TRUE.equals(task.getLeatherDelivered())) {
                task.setLeatherDelivered(true);
                if (task.getLeatherDeliveredAt() == null) {
                    task.setLeatherDeliveredAt(now);
                }
                taskRepository.save(task);
            }
        }
    }

    // ─── Mappers ─────────────────────────────────────────────────────

    private LeatherInventoryResponse toInventoryResponse(LeatherInventoryEntity e, MaterialEntity m, LocalDate lastReceipt) {
        if (m == null && e.getMaterialId() != null) {
            m = materialRepository.findById(e.getMaterialId()).orElse(null);
        }
        return LeatherInventoryResponse.builder()
                .id(e.getId())
                .materialId(e.getMaterialId())
                .materialName(m != null ? m.getName() : null)
                .materialSku(m != null ? m.getSku() : null)
                .quantityAvailable(e.getQuantityAvailable())
                .totalReceived(e.getTotalReceived())
                .totalDelivered(e.getTotalDelivered())
                .updatedAt(e.getUpdatedAt())
                .avgCost(e.getAvgCost())
                .avgCostUpdatedAt(e.getAvgCostUpdatedAt())
                .lastReceiptDate(lastReceipt)
                .build();
    }

    private Map<Long, LocalDate> lastReceiptDates(Collection<Long> ids) {
        Set<Long> clean = ids.stream().filter(Objects::nonNull).collect(Collectors.toSet());
        if (clean.isEmpty()) {
            return Map.of();
        }
        Map<Long, LocalDate> out = new HashMap<>();
        for (Object[] row : movementRepository.findLastEntradaDateByMaterialIds(clean)) {
            out.put((Long) row[0], (LocalDate) row[1]);
        }
        return out;
    }

    private Map<Long, MaterialEntity> materialsById(Collection<Long> ids) {
        Set<Long> clean = ids.stream().filter(Objects::nonNull).collect(Collectors.toSet());
        if (clean.isEmpty()) return Map.of();
        return materialRepository.findAllById(clean).stream()
                .collect(Collectors.toMap(MaterialEntity::getId, Function.identity(), (a, b) -> a));
    }

    /** Lista de movimientos con material, proveedor y OP cargados en tres consultas, no tres por fila. */
    private List<LeatherMovementResponse> toMovementResponses(List<LeatherMovementEntity> list) {
        if (list.isEmpty()) return List.of();
        Map<Long, MaterialEntity> materials = materialsById(list.stream().map(LeatherMovementEntity::getMaterialId).toList());
        Set<Long> supplierIds = list.stream().map(LeatherMovementEntity::getSupplierId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, String> suppliers = supplierIds.isEmpty() ? Map.of() : supplierRepository.findAllById(supplierIds).stream()
                .collect(Collectors.toMap(SupplierEntity::getId, x -> Objects.toString(x.getName(), ""), (a, b) -> a));
        Set<Long> orderIds = list.stream().map(LeatherMovementEntity::getProductionOrderId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, String> orders = orderIds.isEmpty() ? Map.of() : productionOrderRepository.findAllById(orderIds).stream()
                .collect(Collectors.toMap(ProductionOrderEntity::getId, x -> Objects.toString(x.getCode(), ""), (a, b) -> a));
        return list.stream().map(e -> toMovementResponse(e, materials.get(e.getMaterialId()),
                e.getSupplierId() != null ? suppliers.get(e.getSupplierId()) : null,
                e.getProductionOrderId() != null ? orders.get(e.getProductionOrderId()) : null)).toList();
    }

    private LeatherMovementResponse toMovementResponse(LeatherMovementEntity e) {
        MaterialEntity mat = materialRepository.findById(e.getMaterialId()).orElse(null);
        String supplierName = e.getSupplierId() == null ? null : supplierRepository.findById(e.getSupplierId())
                .map(SupplierEntity::getName).orElse(null);
        String productionOrderCode = e.getProductionOrderId() == null ? null
                : productionOrderRepository.findById(e.getProductionOrderId())
                .map(ProductionOrderEntity::getCode).orElse(null);
        return toMovementResponse(e, mat, supplierName, productionOrderCode);
    }

    private LeatherMovementResponse toMovementResponse(LeatherMovementEntity e, MaterialEntity mat,
                                                       String supplierName, String productionOrderCode) {
        String materialName = mat != null ? mat.getName() : null;
        String materialSku = mat != null ? mat.getSku() : null;

        return LeatherMovementResponse.builder()
                .id(e.getId())
                .movementType(e.getMovementType())
                .materialId(e.getMaterialId())
                .materialName(materialName)
                .materialSku(materialSku)
                .quantity(e.getQuantity())
                .unitCost(e.getUnitCost())
                .totalCost(e.getTotalCost())
                .movementDate(e.getMovementDate())
                .supplierId(e.getSupplierId())
                .supplierName(supplierName)
                .purchaseDocument(e.getPurchaseDocument())
                .productionOrderId(e.getProductionOrderId())
                .productionOrderCode(productionOrderCode)
                .deliveredBy(e.getDeliveredBy())
                .receivedBy(e.getReceivedBy())
                .observations(e.getObservations())
                .balanceAfter(e.getBalanceAfter())
                .createdAt(e.getCreatedAt())
                .createdBy(e.getCreatedBy())
                .build();
    }
}

