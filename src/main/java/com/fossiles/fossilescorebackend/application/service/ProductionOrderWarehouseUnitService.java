package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.request.WarehouseItemReceiptRequest;
import com.fossiles.fossilescorebackend.application.dto.request.WarehouseUnitReceiptRequest;
import com.fossiles.fossilescorebackend.application.dto.response.WarehouseLfReceiptResponse;
import com.fossiles.fossilescorebackend.application.dto.response.WarehouseUnitResponse;
import com.fossiles.fossilescorebackend.application.dto.response.WarehouseWorkspaceResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.*;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.*;
import com.fossiles.fossilescorebackend.infrastructure.util.CinchoProductUtils;
import com.fossiles.fossilescorebackend.infrastructure.util.CinchoSizeKeys;
import com.fossiles.fossilescorebackend.infrastructure.util.ProductInventorySizesJson;
import com.fossiles.fossilescorebackend.infrastructure.util.ProductionPlanningConstants;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ProductionOrderWarehouseUnitService {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_RECEIVED = "RECEIVED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String REF_ONLINE_SALE = "ONLINE_SALE";
    public static final String REF_PRODUCT_SHIPMENT = "PRODUCT_SHIPMENT";
    /** Pieza de OPV/OPC de Luis Felipe entregada al cerrar la recepción (sale de la reserva). */
    public static final String REF_VENDOR_DELIVERY = "VENDOR_DELIVERY";

    private final SystemConfigRepository systemConfigRepository;
    private final ProductionOrderRepository productionOrderRepository;
    private final ProductionOrderItemRepository productionOrderItemRepository;
    private final ProductionOrderWarehouseUnitRepository unitRepository;
    private final ProductRepository productRepository;
    private final ColorRepository colorRepository;
    private final ProductInventoryService productInventoryService;
    private final InventoryLocationTypeRepository inventoryLocationTypeRepository;
    private final LocationRepository locationRepository;
    private final WarehouseOrderViewAssembler warehouseOrderViewAssembler;
    private final SecurityUtil securityUtil;
    private final ProductionTaskLifecycleService productionTaskLifecycleService;
    private final TaskRepository taskRepository;
    private final TaskItemRepository taskItemRepository;
    private final DocumentSeriesRepository documentSeriesRepository;
    private final ProductShipmentDetailRepository shipmentDetailRepository;
    private final OnlineSaleItemRepository onlineSaleItemRepository;
    private final OnlineSaleRepository onlineSaleRepository;
    private final OnlineSaleReturnsWarehouseLocator returnsWarehouseLocator;

    /** Estados de venta en línea que ya no se despachan: sus piezas son stock de Devoluciones. */
    private static final Set<String> CLOSED_ONLINE_SALE_STATUSES = Set.of("ANULADA", "CANCELADO", "DEVOLUCION");

    private boolean isClosedOnlineSale(Long onlineSaleId) {
        if (onlineSaleId == null) {
            return false;
        }
        return onlineSaleRepository.findById(onlineSaleId)
                .map(s -> s.getStatus() != null && CLOSED_ONLINE_SALE_STATUSES.contains(s.getStatus().trim()))
                .orElse(false);
    }

    /**
     * Al anular una venta en línea, las piezas de su OPL que ya se recibieron en Bodega PT y no salieron
     * pasan a Devoluciones (TRANSFER_OUT en PT + RETURN en Devoluciones). Idempotente por pieza.
     *
     * @return unidades trasladadas en esta llamada
     */
    @Transactional(rollbackFor = Exception.class)
    public BigDecimal moveReceivedUnitsToReturns(Long onlineSaleId, String saleRef, String description)
            throws BusinessException {
        if (onlineSaleId == null) {
            return BigDecimal.ZERO;
        }
        LocationEntity returns = returnsWarehouseLocator.find().orElse(null);
        if (returns == null) {
            return BigDecimal.ZERO;
        }
        LocationEntity bodega = getFinishedGoodsLocation();
        BigDecimal moved = BigDecimal.ZERO;
        for (ProductionOrderItemEntity item : productionOrderItemRepository.findByOnlineSaleId(onlineSaleId)) {
            if (item.getProductId() == null) {
                continue;
            }
            for (ProductionOrderWarehouseUnitEntity unit
                    : unitRepository.findByProductionOrderItemIdOrderBySizeKeyAscUnitSeqAsc(item.getId())) {
                if (!STATUS_RECEIVED.equals(normalizeReceiptStatus(unit.getReceiptStatus()))
                        || unit.getShippedAt() != null) {
                    continue;
                }
                // Solo lo que entró a PT; lo recibido directo en Devoluciones ya está ahí.
                boolean enteredPt = productInventoryService.hasProductKardexMovement(
                        "PRODUCTION_ORDER_WH_UNIT", unit.getId(), "PRODUCTION_ENTRY",
                        item.getProductId(), bodega.getId(), item.getColorId());
                if (!enteredPt) {
                    continue;
                }
                String sizeKey = unit.getSizeKey() == null || unit.getSizeKey().isBlank() ? null : unit.getSizeKey();
                moved = moved.add(productInventoryService.transferFromBodegaPtToReturns(
                        item.getProductId(),
                        item.getColorId(),
                        sizeKey,
                        BigDecimal.ONE,
                        returns.getId(),
                        onlineSaleId,
                        saleRef,
                        description,
                        unit.getId()));
            }
        }
        return moved;
    }

    /** Tareas cuyo trabajo de producción ya terminó (la que espera a bodega también ya está hecha). */
    private static final Set<String> PRODUCED_TASK_STATUSES =
            Set.of("COMPLETED", ProductionTaskLifecycleService.STATUS_AWAITING_WAREHOUSE);

    /**
     * Al anular una venta en línea, lo que producción ya terminó pero Bodega nunca recibió (la OPL quedó
     * lista para despacho sin pasar por recepción) entra a Devoluciones: se recibe la pieza como lo haría
     * Bodega y, por estar la venta cerrada, cae en Devoluciones. Lo que no se produjo no se toca.
     * Llamar con la venta ya en ANULADA. Idempotente: solo recibe piezas aún pendientes.
     *
     * @return piezas ingresadas a Devoluciones en esta llamada
     */
    @Transactional(rollbackFor = Exception.class)
    public int receiveProducedUnitsToReturns(Long onlineSaleId) throws BusinessException, ResourceNotFoundException {
        return receiveProducedUnitsOfClosedSale(onlineSaleId, false);
    }

    /**
     * Igual que {@link #receiveProducedUnitsToReturns}, pero quien anula elige la bodega: con
     * {@code toFinishedGoods} las piezas entran a Bodega PT en lugar de Devoluciones.
     */
    @Transactional(rollbackFor = Exception.class)
    public int receiveProducedUnitsOfClosedSale(Long onlineSaleId, boolean toFinishedGoods)
            throws BusinessException, ResourceNotFoundException {
        if (onlineSaleId == null || !isClosedOnlineSale(onlineSaleId)) {
            return 0;
        }
        List<ProductionOrderItemEntity> saleItems = productionOrderItemRepository.findByOnlineSaleId(onlineSaleId);
        if (saleItems == null || saleItems.isEmpty()) {
            return 0;
        }
        LocationEntity bodega = getFinishedGoodsLocation();
        LocationEntity forcedTarget = toFinishedGoods ? bodega : null;
        Long userId = securityUtil.getCurrentUserId();
        LocalDateTime now = LocalDateTime.now();
        int receivedTotal = 0;

        for (ProductionOrderItemEntity item : saleItems) {
            if (item.getProductId() == null || item.getProductionOrderId() == null) {
                continue;
            }
            int produced = producedQuantity(item);
            if (produced <= 0) {
                continue;
            }
            ProductionOrderEntity po = productionOrderRepository.findById(item.getProductionOrderId()).orElse(null);
            if (po == null) {
                continue;
            }
            // Solo las piezas de esta línea: crear las de toda la OP haría esperar a bodega a otras ventas.
            reconcileUnitsForItem(po, item);
            List<ProductionOrderWarehouseUnitEntity> units =
                    unitRepository.findByProductionOrderItemIdOrderBySizeKeyAscUnitSeqAsc(item.getId());
            long alreadyIn = units.stream()
                    .filter(u -> u.getShippedAt() != null
                            || STATUS_RECEIVED.equals(normalizeReceiptStatus(u.getReceiptStatus())))
                    .count();
            int toReceive = (int) Math.max(0, produced - alreadyIn);
            if (toReceive == 0) {
                continue;
            }
            ProductEntity product = productRepository.findById(item.getProductId()).orElse(null);
            int receivedHere = 0;
            for (ProductionOrderWarehouseUnitEntity unit : units) {
                if (receivedHere >= toReceive) {
                    break;
                }
                if (unit.getShippedAt() != null
                        || !STATUS_PENDING.equals(normalizeReceiptStatus(unit.getReceiptStatus()))) {
                    continue;
                }
                receiveSingleUnit(po, item, product, unit, bodega, userId, now, forcedTarget);
                receivedHere++;
            }
            if (receivedHere > 0) {
                syncItemReceivedQty(item);
                productionOrderItemRepository.save(item);
                productionTaskLifecycleService.tryCompleteTasksAfterWarehouseReceipt(po.getId(), item.getId(), now);
                receivedTotal += receivedHere;
            }
        }
        return receivedTotal;
    }

    /**
     * Piezas de la línea que producción ya terminó: suma de sus tareas hechas, sin contar reprocesos
     * (rehacen una pieza ya contada) y sin pasar de lo pedido.
     */
    private int producedQuantity(ProductionOrderItemEntity item) {
        List<Long> taskIds = taskItemRepository.findDistinctTaskIdsByProductionOrderItemIdIn(List.of(item.getId()));
        if (taskIds == null || taskIds.isEmpty()) {
            return 0;
        }
        Set<Long> doneTaskIds = taskRepository.findAllById(taskIds).stream()
                .filter(t -> t.getStatus() != null && PRODUCED_TASK_STATUSES.contains(t.getStatus().trim()))
                .filter(t -> t.getObservations() == null || !t.getObservations().startsWith("REPROCESO"))
                .map(TaskEntity::getId)
                .collect(Collectors.toSet());
        if (doneTaskIds.isEmpty()) {
            return 0;
        }
        int produced = taskItemRepository.findByTaskIdIn(new ArrayList<>(doneTaskIds)).stream()
                .filter(ti -> Objects.equals(ti.getProductionOrderItemId(), item.getId()))
                .mapToInt(ti -> ti.getQuantity() != null ? Math.max(ti.getQuantity(), 0) : 0)
                .sum();
        int ordered = item.getQuantity() != null ? Math.max(item.getQuantity(), 0) : 0;
        return Math.min(produced, ordered);
    }

    /** Línea de la OPL de una venta que producción todavía no termina. */
    public record UnproducedLine(ProductionOrderItemEntity item, String label, int ordered, int produced) {
        public int missing() {
            return Math.max(0, ordered - produced);
        }
    }

    /**
     * Líneas de la OPL de una venta en línea que producción no ha terminado (tarea COMPLETED o esperando
     * a bodega). Vacío = todo producido.
     */
    @Transactional(readOnly = true)
    public List<UnproducedLine> unproducedSaleLines(Long productionOrderId, Long onlineSaleId) {
        List<UnproducedLine> out = new ArrayList<>();
        if (productionOrderId == null || onlineSaleId == null) {
            return out;
        }
        for (ProductionOrderItemEntity item : productionOrderItemRepository.findByProductionOrderId(productionOrderId)) {
            if (!Objects.equals(item.getOnlineSaleId(), onlineSaleId)) {
                continue;
            }
            int ordered = item.getQuantity() != null ? Math.max(item.getQuantity(), 0) : 0;
            if (ordered == 0) {
                continue;
            }
            int produced = producedQuantity(item);
            if (produced >= ordered) {
                continue;
            }
            ProductEntity product = item.getProductId() != null
                    ? productRepository.findById(item.getProductId()).orElse(null)
                    : null;
            String name = product == null ? "producto"
                    : ((product.getCode() != null ? product.getCode() + " " : "")
                            + (product.getName() != null ? product.getName() : "")).trim();
            out.add(new UnproducedLine(item, name, ordered, produced));
        }
        return out;
    }

    /** «producción todavía no termina X (producidas 0 de 1) de OPL-1»: base de los mensajes del guardia. */
    public String notProducedText(Long productionOrderId, List<UnproducedLine> lines) {
        String code = productionOrderRepository.findById(productionOrderId)
                .map(ProductionOrderEntity::getCode).orElse("la orden");
        return "producción todavía no termina " + lines.stream()
                .map(l -> l.label() + " (producidas " + l.produced() + " de " + l.ordered() + ")")
                .collect(Collectors.joining(", ")) + " de " + code;
    }

    /** Interruptor del guardia «no recibir ni enviar lo que producción no ha terminado». */
    public static final String CONFIG_BLOCK_UNPRODUCED = "bodega.envio.bloquear_sin_producir";

    /**
     * ¿Está encendido el guardia? Apagado mientras no exista la llave o no diga {@code true}: bodega
     * recibe y envía como antes, aunque la tarea de producción siga abierta.
     */
    @Transactional(readOnly = true)
    public boolean blocksUnproduced() {
        return systemConfigRepository.findByConfigKey(CONFIG_BLOCK_UNPRODUCED)
                .map(config -> "true".equalsIgnoreCase(String.valueOf(config.getConfigValue()).trim()))
                .orElse(false);
    }

    /**
     * Guardia de la recepción por QR: no entra a Bodega PT una pieza que producción no ha terminado.
     * Sin esto, bodega recibía y despachaba una venta con la tarea pendiente (caso OPL-1772).
     */
    @Transactional(readOnly = true)
    public void assertSaleLinesProduced(Long productionOrderId, Long onlineSaleId, String action)
            throws BusinessException {
        if (!blocksUnproduced()) {
            return;
        }
        List<UnproducedLine> lines = unproducedSaleLines(productionOrderId, onlineSaleId);
        if (!lines.isEmpty()) {
            throw new BusinessException("No se puede " + action + ": "
                    + notProducedText(productionOrderId, lines) + ".");
        }
    }

    /**
     * Bodega surtió de stock estas líneas, así que ya no se producen: cierra sus tareas abiertas (sin
     * comisión, nadie las hizo). Una tarea que además lleva piezas de otra línea no se toca.
     *
     * @return tareas cerradas
     */
    @Transactional(rollbackFor = Exception.class)
    public int closeTasksFilledFromStock(Collection<Long> productionOrderItemIds, String saleRef) {
        if (productionOrderItemIds == null || productionOrderItemIds.isEmpty()) {
            return 0;
        }
        Set<Long> filled = new HashSet<>(productionOrderItemIds);
        List<Long> taskIds = taskItemRepository.findDistinctTaskIdsByProductionOrderItemIdIn(new ArrayList<>(filled));
        if (taskIds == null || taskIds.isEmpty()) {
            return 0;
        }
        Map<Long, List<TaskItemEntity>> itemsByTask = taskItemRepository.findByTaskIdIn(new ArrayList<>(taskIds)).stream()
                .collect(Collectors.groupingBy(TaskItemEntity::getTaskId));
        int closed = 0;
        LocalDateTime now = LocalDateTime.now();
        for (TaskEntity task : taskRepository.findAllById(taskIds)) {
            String status = task.getStatus() == null ? "" : task.getStatus().trim();
            if ("COMPLETED".equals(status) || "CANCELLED".equals(status)
                    || ProductionTaskLifecycleService.STATUS_AWAITING_WAREHOUSE.equals(status)) {
                continue;
            }
            boolean onlyFilledLines = itemsByTask.getOrDefault(task.getId(), List.of()).stream()
                    .allMatch(ti -> ti.getProductionOrderItemId() != null && filled.contains(ti.getProductionOrderItemId()));
            if (!onlyFilledLines) {
                continue;
            }
            String note = "Cerrada sin producir: bodega surtió de stock la venta " + saleRef;
            String obs = task.getObservations() == null || task.getObservations().isBlank()
                    ? note : task.getObservations().trim() + " | " + note;
            task.setObservations(obs.length() > 500 ? obs.substring(0, 500) : obs);
            task.setStatus("COMPLETED");
            if (task.getCompletedAt() == null) {
                task.setCompletedAt(now);
            }
            task.setCommissionEligible(false);
            taskRepository.save(task);
            closed++;
        }
        return closed;
    }

    /** Cómo va cada línea de OPL de una venta: lo pedido, lo producido y dónde está físicamente. */
    public record SaleProductionLine(
            Long productionOrderItemId,
            Long onlineSaleItemId,
            String productionOrderCode,
            Long productId,
            Long colorId,
            int ordered,
            int produced,
            /* Recibidas en Bodega PT y sin salir. */
            int inFinishedGoods,
            /* Recibidas directo en Devoluciones (venta ya cerrada al recibir). */
            int inReturns,
            /* Producidas que Bodega todavía no ha recibido. */
            int producedNotReceived,
            int shipped) {
    }

    /** Estado de producción y recepción de las líneas de OPL de una venta en línea (solo lectura). */
    @Transactional(readOnly = true)
    public List<SaleProductionLine> productionStatusForSale(Long onlineSaleId) throws BusinessException {
        if (onlineSaleId == null) {
            return List.of();
        }
        List<ProductionOrderItemEntity> items = productionOrderItemRepository.findByOnlineSaleId(onlineSaleId);
        if (items == null || items.isEmpty()) {
            return List.of();
        }
        LocationEntity bodega = getFinishedGoodsLocation();
        Map<Long, String> codes = new HashMap<>();
        List<SaleProductionLine> out = new ArrayList<>();
        for (ProductionOrderItemEntity item : items) {
            if (item.getProductId() == null) {
                continue;
            }
            String code = item.getProductionOrderId() == null ? null
                    : codes.computeIfAbsent(item.getProductionOrderId(), id -> productionOrderRepository.findById(id)
                            .map(ProductionOrderEntity::getCode).orElse(null));
            int inPt = 0;
            int inReturns = 0;
            int shipped = 0;
            for (ProductionOrderWarehouseUnitEntity unit
                    : unitRepository.findByProductionOrderItemIdOrderBySizeKeyAscUnitSeqAsc(item.getId())) {
                if (unit.getShippedAt() != null) {
                    shipped++;
                    continue;
                }
                if (!STATUS_RECEIVED.equals(normalizeReceiptStatus(unit.getReceiptStatus()))) {
                    continue;
                }
                boolean enteredPt = productInventoryService.hasProductKardexMovement(
                        "PRODUCTION_ORDER_WH_UNIT", unit.getId(), "PRODUCTION_ENTRY",
                        item.getProductId(), bodega.getId(), item.getColorId());
                if (enteredPt) {
                    inPt++;
                } else {
                    inReturns++;
                }
            }
            int ordered = item.getQuantity() != null ? Math.max(item.getQuantity(), 0) : 0;
            int received = inPt + inReturns + shipped;
            int produced = Math.max(producedQuantity(item), Math.min(received, ordered));
            out.add(new SaleProductionLine(
                    item.getId(),
                    item.getOnlineSaleItemId(),
                    code,
                    item.getProductId(),
                    item.getColorId(),
                    ordered,
                    produced,
                    inPt,
                    inReturns,
                    Math.max(0, produced - received),
                    shipped));
        }
        return out;
    }

    private static final int LF_RECEIPT_LIST_LIMIT = 60;

    /** La orden está completa cuando todas sus piezas ya se recibieron (las rechazadas no cuentan). */
    private static boolean isReceiptComplete(int totalUnits, int receivedUnits) {
        return totalUnits > 0 && receivedUnits >= totalUnits;
    }

    private static boolean isLuisFelipeOpv(ProductionOrderEntity po) {
        return po != null && ProductionPlanningConstants.isLuisFelipeVendorOrder(
                po.getSellerName(), po.getOrderType(), po.getCode());
    }

    /** Estos endpoints no piden login (dispositivo de bodega), así que solo sirven para las OPV de Luis Felipe. */
    private ProductionOrderEntity requireLuisFelipeOpv(Long productionOrderId)
            throws ResourceNotFoundException, BusinessException {
        ProductionOrderEntity po = productionOrderRepository.findById(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", productionOrderId));
        if (!isLuisFelipeOpv(po)) {
            throw new BusinessException("Solo las OPV de Luis Felipe se reciben pieza por pieza en la reserva.");
        }
        return po;
    }

    /** OPV de Luis Felipe con la recepción abierta y cuántas piezas lleva recibidas cada una. */
    @Transactional(readOnly = true)
    public List<WarehouseLfReceiptResponse> listLuisFelipeReceipts(String query) {
        String needle = query == null ? "" : query.trim().toUpperCase(Locale.ROOT);
        List<ProductionOrderEntity> orders = productionOrderRepository.findLuisFelipeOrdersWithOpenWarehouseReceipt()
                .stream()
                .filter(ProductionOrderWarehouseUnitService::isLuisFelipeOpv)
                .filter(po -> needle.isEmpty()
                        || (po.getCode() != null && po.getCode().toUpperCase(Locale.ROOT).contains(needle)))
                .limit(LF_RECEIPT_LIST_LIMIT)
                .collect(Collectors.toList());
        Map<Long, List<ProductionOrderItemEntity>> itemsByOrder = productionOrderItemRepository
                .findByProductionOrderIdIn(orders.stream().map(ProductionOrderEntity::getId).collect(Collectors.toList()))
                .stream()
                .collect(Collectors.groupingBy(ProductionOrderItemEntity::getProductionOrderId));
        return orders.stream().map(po -> {
            List<ProductionOrderItemEntity> items = itemsByOrder.getOrDefault(po.getId(), List.of());
            int total = items.stream().mapToInt(i -> i.getQuantity() != null ? Math.max(i.getQuantity(), 0) : 0).sum();
            int received = items.stream()
                    .mapToInt(i -> i.getWarehouseReceivedQty() != null ? Math.max(i.getWarehouseReceivedQty(), 0) : 0)
                    .sum();
            return WarehouseLfReceiptResponse.builder()
                    .productionOrderId(po.getId())
                    .productionOrderCode(po.getCode())
                    .status(po.getStatus())
                    .deliveryDate(po.getDeliveryDate())
                    .totalUnits(total)
                    .receivedUnits(received)
                    .complete(isReceiptComplete(total, received))
                    .build();
        }).collect(Collectors.toList());
    }

    @Transactional(rollbackFor = Exception.class)
    public WarehouseWorkspaceResponse getLuisFelipeWorkspace(Long productionOrderId)
            throws ResourceNotFoundException, BusinessException {
        requireLuisFelipeOpv(productionOrderId);
        return getWorkspace(productionOrderId);
    }

    /**
     * Recibe en la reserva las piezas pendientes que indique cada línea (las primeras de la línea), sin
     * escoger pieza por pieza. La orden se puede recibir en varias tandas hasta completarla.
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> receiveItemQuantities(Long productionOrderId, WarehouseItemReceiptRequest request)
            throws ResourceNotFoundException, BusinessException {
        requireLuisFelipeOpv(productionOrderId);
        List<WarehouseItemReceiptRequest.Line> lines = request == null || request.getLines() == null
                ? List.of()
                : request.getLines().stream()
                        .filter(l -> l != null && l.getProductionOrderItemId() != null && l.getQuantity() > 0)
                        .collect(Collectors.toList());
        if (lines.isEmpty()) {
            throw new BusinessException("Indique cuántas piezas recibe.");
        }
        ProductionOrderEntity po = productionOrderRepository.findByIdForUpdate(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", productionOrderId));
        ensureUnitsForOrder(po);
        List<WarehouseUnitReceiptRequest.UnitUpdate> updates = new ArrayList<>();
        for (WarehouseItemReceiptRequest.Line line : lines) {
            String sizeKey = normalizeUnitSizeKey(line.getSizeKey());
            List<ProductionOrderWarehouseUnitEntity> pending = unitRepository
                    .findByProductionOrderItemIdOrderBySizeKeyAscUnitSeqAsc(line.getProductionOrderItemId()).stream()
                    .filter(u -> Objects.equals(u.getProductionOrderId(), productionOrderId))
                    .filter(u -> STATUS_PENDING.equals(normalizeReceiptStatus(u.getReceiptStatus())))
                    .filter(u -> normalizeUnitSizeKey(u.getSizeKey()).equals(sizeKey))
                    .collect(Collectors.toList());
            if (pending.size() < line.getQuantity()) {
                throw new BusinessException("En esa línea solo quedan " + pending.size()
                        + " pieza(s) por recibir y se pidieron " + line.getQuantity() + ".");
            }
            pending.subList(0, line.getQuantity()).forEach(u -> updates.add(
                    WarehouseUnitReceiptRequest.UnitUpdate.builder()
                            .unitId(u.getId())
                            .receiptStatus(STATUS_RECEIVED)
                            .build()));
        }
        return updateUnitsReceipt(productionOrderId, WarehouseUnitReceiptRequest.builder().units(updates).build());
    }

    @Transactional(rollbackFor = Exception.class)
    public WarehouseWorkspaceResponse getWorkspace(Long productionOrderId) throws ResourceNotFoundException {
        ProductionOrderEntity po = productionOrderRepository.findById(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", productionOrderId));
        ensureUnitsForOrder(po);
        List<ProductionOrderWarehouseUnitEntity> units = unitRepository
                .findByProductionOrderIdOrderByProductionOrderItemIdAscSizeKeyAscUnitSeqAsc(productionOrderId);
        Map<Long, ProductionOrderItemEntity> itemsById = productionOrderItemRepository.findByProductionOrderId(productionOrderId)
                .stream()
                .collect(Collectors.toMap(ProductionOrderItemEntity::getId, i -> i, (a, b) -> a));
        List<WarehouseUnitResponse> unitResponses = units.stream()
                .map(u -> toUnitResponse(u, itemsById.get(u.getProductionOrderItemId())))
                .collect(Collectors.toList());
        return WarehouseWorkspaceResponse.builder()
                .order(warehouseOrderViewAssembler.toWarehouseView(po))
                .units(unitResponses)
                .summary(buildSummary(po, units))
                .build();
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> updateUnitsReceipt(Long productionOrderId, WarehouseUnitReceiptRequest request)
            throws ResourceNotFoundException, BusinessException {
        ProductionOrderEntity po = productionOrderRepository.findByIdForUpdate(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", productionOrderId));
        if (po.getWarehouseReceiptClosedAt() != null) {
            throw new BusinessException("La recepción en bodega de esta orden ya fue cerrada.");
        }
        if (request == null || request.getUnits() == null || request.getUnits().isEmpty()) {
            throw new BusinessException("Debe indicar al menos una pieza para actualizar.");
        }

        ensureUnitsForOrder(po);
        LocationEntity bodega = getFinishedGoodsLocation();
        Long userId = securityUtil.getCurrentUserId();
        LocalDateTime now = LocalDateTime.now();

        Map<Long, ProductionOrderItemEntity> itemsById = productionOrderItemRepository.findByProductionOrderId(productionOrderId)
                .stream()
                .collect(Collectors.toMap(ProductionOrderItemEntity::getId, i -> i, (a, b) -> a));

        int receivedCount = 0;
        int rejectedCount = 0;

        for (WarehouseUnitReceiptRequest.UnitUpdate update : request.getUnits()) {
            if (update == null || update.getUnitId() == null) {
                continue;
            }
            ProductionOrderWarehouseUnitEntity unit = unitRepository.findById(update.getUnitId())
                    .orElseThrow(() -> new BusinessException("Pieza no encontrada: " + update.getUnitId()));
            if (!Objects.equals(unit.getProductionOrderId(), productionOrderId)) {
                throw new BusinessException("La pieza no pertenece a esta orden de producción.");
            }
            if (unit.getShippedAt() != null) {
                throw new BusinessException("No se puede modificar la pieza " + unit.getUnitLabel() + " porque ya fue enviada.");
            }

            String target = normalizeReceiptStatus(update.getReceiptStatus());
            String previous = normalizeReceiptStatus(unit.getReceiptStatus());

            if (target.equals(previous)) {
                continue;
            }

            ProductionOrderItemEntity item = itemsById.get(unit.getProductionOrderItemId());
            if (item == null) {
                throw new BusinessException("Ítem de orden no encontrado para la pieza.");
            }
            ProductEntity product = item.getProductId() != null
                    ? productRepository.findById(item.getProductId()).orElse(null)
                    : null;

            if (STATUS_RECEIVED.equals(target)) {
                if (!STATUS_PENDING.equals(previous)) {
                    throw new BusinessException("Solo se puede recibir una pieza en estado pendiente.");
                }
                receiveSingleUnit(po, item, product, unit, bodega, userId, now);
                receivedCount++;
            } else if (STATUS_REJECTED.equals(target)) {
                if (!STATUS_PENDING.equals(previous)) {
                    throw new BusinessException("Solo se puede rechazar una pieza en estado pendiente.");
                }
                String reason = trimToNull(update.getRejectionReason());
                if (reason == null) {
                    throw new BusinessException("Indique motivo de rechazo para " + unit.getUnitLabel());
                }
                unit.setReceiptStatus(STATUS_REJECTED);
                unit.setRejectionReason(reason);
                unit.setReceivedAt(null);
                unit.setReceivedBy(null);
                unitRepository.save(unit);
                createReprocessTask(po, item, product, 1, reason);
                rejectedCount++;
            } else if (STATUS_PENDING.equals(target)) {
                throw new BusinessException("No se puede revertir una pieza a pendiente desde esta pantalla.");
            }

            syncItemReceivedQty(item);
            productionOrderItemRepository.save(item);
            if (STATUS_RECEIVED.equals(target)) {
                productionTaskLifecycleService.tryCompleteTasksAfterWarehouseReceipt(
                        productionOrderId, item.getId(), now);
            }
        }

        if (receivedCount == 0 && rejectedCount == 0) {
            throw new BusinessException("No hubo cambios en las piezas indicadas.");
        }
        if (rejectedCount > 0 && !"COMPLETED".equals(po.getStatus())) {
            po.setStatus("IN_PROGRESS");
            productionOrderRepository.save(po);
        }

        List<ProductionOrderWarehouseUnitEntity> allUnits = unitRepository
                .findByProductionOrderIdOrderByProductionOrderItemIdAscSizeKeyAscUnitSeqAsc(productionOrderId);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("message", "Piezas actualizadas en bodega PT.");
        result.put("receivedCount", receivedCount);
        result.put("rejectedCount", rejectedCount);
        result.put("summary", buildSummary(po, allUnits));
        return result;
    }

    /**
     * Recepción en Bodega PT de todas las piezas pendientes vinculadas a una venta online (OPL).
     * Idempotente: si ya están recibidas, no falla y reporta conteos.
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> receivePendingUnitsForOnlineSale(Long onlineSaleId)
            throws ResourceNotFoundException, BusinessException {
        if (onlineSaleId == null) {
            throw new BusinessException("Debes indicar la venta online.");
        }
        List<ProductionOrderItemEntity> saleItems = productionOrderItemRepository.findByOnlineSaleId(onlineSaleId);
        if (saleItems == null || saleItems.isEmpty()) {
            throw new BusinessException(
                    "Esta venta no tiene piezas de orden de producción para recepción en bodega.");
        }
        Long productionOrderId = saleItems.stream()
                .map(ProductionOrderItemEntity::getProductionOrderId)
                .filter(Objects::nonNull)
                .findFirst()
                .orElseThrow(() -> new BusinessException("No se encontró la orden de producción de esta venta."));

        ProductionOrderEntity po = productionOrderRepository.findByIdForUpdate(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", productionOrderId));
        if (po.getWarehouseReceiptClosedAt() != null) {
            throw new BusinessException("La recepción en bodega de esta orden ya fue cerrada.");
        }

        ensureUnitsForOrder(po);
        LocationEntity bodega = getFinishedGoodsLocation();
        Long userId = securityUtil.getCurrentUserId();
        LocalDateTime now = LocalDateTime.now();

        Set<Long> saleItemIds = saleItems.stream()
                .map(ProductionOrderItemEntity::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        Map<Long, ProductionOrderItemEntity> itemsById = saleItems.stream()
                .collect(Collectors.toMap(ProductionOrderItemEntity::getId, i -> i, (a, b) -> a, LinkedHashMap::new));

        List<ProductionOrderWarehouseUnitEntity> units = unitRepository
                .findByProductionOrderIdAndProductionOrderItemIdIn(productionOrderId, new ArrayList<>(saleItemIds));

        int receivedNow = 0;
        int alreadyReceived = 0;
        int rejected = 0;
        int shipped = 0;
        int pendingBefore = 0;

        for (ProductionOrderWarehouseUnitEntity unit : units) {
            String status = normalizeReceiptStatus(unit.getReceiptStatus());
            if (unit.getShippedAt() != null) {
                shipped++;
                continue;
            }
            if (STATUS_REJECTED.equals(status)) {
                rejected++;
                continue;
            }
            if (STATUS_RECEIVED.equals(status)) {
                alreadyReceived++;
                continue;
            }
            if (pendingBefore == 0) {
                // Solo al haber algo por recibir: lo ya recibido sigue respondiendo como antes.
                assertSaleLinesProduced(productionOrderId, onlineSaleId, "recibir en bodega");
            }
            pendingBefore++;
            ProductionOrderItemEntity item = itemsById.get(unit.getProductionOrderItemId());
            if (item == null) {
                throw new BusinessException("Ítem de orden no encontrado para la pieza.");
            }
            ProductEntity product = item.getProductId() != null
                    ? productRepository.findById(item.getProductId()).orElse(null)
                    : null;
            receiveSingleUnit(po, item, product, unit, bodega, userId, now);
            syncItemReceivedQty(item);
            productionOrderItemRepository.save(item);
            productionTaskLifecycleService.tryCompleteTasksAfterWarehouseReceipt(
                    productionOrderId, item.getId(), now);
            receivedNow++;
        }

        List<ProductionOrderWarehouseUnitEntity> allSaleUnits = unitRepository
                .findByProductionOrderIdAndProductionOrderItemIdIn(productionOrderId, new ArrayList<>(saleItemIds));

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("message", receivedNow > 0
                ? ("Recepción en bodega: " + receivedNow + " pieza(s) de la venta OPL.")
                : (alreadyReceived > 0
                        ? "Las piezas de esta venta ya estaban recibidas en bodega."
                        : "No hay piezas pendientes de recepción para esta venta."));
        result.put("onlineSaleId", onlineSaleId);
        result.put("productionOrderId", productionOrderId);
        result.put("receivedCount", receivedNow);
        result.put("alreadyReceivedCount", alreadyReceived);
        result.put("rejectedCount", rejected);
        result.put("shippedCount", shipped);
        result.put("pendingBefore", pendingBefore);
        result.put("summary", buildSummary(po, allSaleUnits));
        return result;
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> closeWarehouseReceipt(Long productionOrderId) throws ResourceNotFoundException, BusinessException {
        ProductionOrderEntity po = productionOrderRepository.findByIdForUpdate(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", productionOrderId));
        ensureUnitsForOrder(po);
        long pending = unitRepository.countByProductionOrderIdAndReceiptStatus(productionOrderId, STATUS_PENDING);
        if (pending > 0) {
            throw new BusinessException("Aún hay " + pending + " pieza(s) pendientes de recepción. No se puede cerrar la orden en bodega.");
        }
        LocalDateTime closedAt = LocalDateTime.now();
        int released = isReserveOrder(po) ? releaseReservedUnits(po, closedAt) : 0;
        po.setWarehouseReceiptClosedAt(closedAt);
        productionOrderRepository.save(po);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("releasedFromReserve", released);
        result.put("message", "Recepción en bodega cerrada para la orden " + po.getCode());
        result.put("warehouseReceiptClosedAt", po.getWarehouseReceiptClosedAt());
        return result;
    }

    private static boolean isReserveOrder(ProductionOrderEntity po) {
        return po != null && ProductionPlanningConstants.isLuisFelipeReserveOrder(
                po.getSellerName(), po.getOrderType(), po.getCode());
    }

    /**
     * Cierre de recepción de una OPV/OPC de Luis Felipe: las piezas recibidas ya se entregan al
     * vendedor, así que salen de la reserva (no quedan en stock ni en Devoluciones). Idempotente por
     * pieza. Las piezas recibidas antes de existir la reserva viven en Bodega PT y salen de ahí.
     *
     * @return piezas liberadas en esta llamada
     */
    private int releaseReservedUnits(ProductionOrderEntity po, LocalDateTime now)
            throws BusinessException, ResourceNotFoundException {
        LocationEntity reserve = productInventoryService.getOrCreateReserveLocation();
        LocationEntity bodega = getFinishedGoodsLocation();
        Long userId = securityUtil.getCurrentUserId();
        Map<Long, ProductionOrderItemEntity> itemsById = productionOrderItemRepository
                .findByProductionOrderId(po.getId()).stream()
                .collect(Collectors.toMap(ProductionOrderItemEntity::getId, i -> i, (a, b) -> a));
        int released = 0;
        for (ProductionOrderWarehouseUnitEntity unit : unitRepository
                .findByProductionOrderIdOrderByProductionOrderItemIdAscSizeKeyAscUnitSeqAsc(po.getId())) {
            if (!STATUS_RECEIVED.equals(normalizeReceiptStatus(unit.getReceiptStatus()))) {
                continue;
            }
            ProductionOrderItemEntity item = itemsById.get(unit.getProductionOrderItemId());
            if (item == null || item.getProductId() == null) {
                continue;
            }
            if (releasedFrom(unit, item, reserve) || releasedFrom(unit, item, bodega)) {
                continue;
            }
            String sizeKey = unit.getSizeKey() == null || unit.getSizeKey().isBlank() ? null : unit.getSizeKey();
            boolean inReserve = productInventoryService
                    .getAvailableQuantity(item.getProductId(), reserve.getId(), item.getColorId(), sizeKey)
                    .compareTo(BigDecimal.ONE) >= 0;
            LocationEntity from = inReserve ? reserve : bodega;
            productInventoryService.decrementInventory(
                    item.getProductId(),
                    from.getId(),
                    item.getColorId(),
                    BigDecimal.ONE,
                    "PRODUCTION_ORDER_WH_UNIT",
                    unit.getId(),
                    po.getCode() + "-WH-UNIT-" + unit.getId(),
                    "Entrega a vendedor al cerrar recepción: " + unit.getUnitLabel(),
                    sizeKey,
                    ProductInventoryService.MOVEMENT_RESERVE_RELEASE,
                    unit.getId());
            if (unit.getShippedAt() == null) {
                unit.setShippedAt(now);
                unit.setShippedBy(userId);
                unit.setShipmentRefType(REF_VENDOR_DELIVERY);
                unitRepository.save(unit);
            }
            released++;
        }
        return released;
    }

    /**
     * La pieza sigue entregada desde esa ubicación: su salida menos lo que se haya regresado al anular o
     * regresar el envío. Así una pieza regresada a la reserva puede volver a salir.
     */
    private boolean releasedFrom(
            ProductionOrderWarehouseUnitEntity unit, ProductionOrderItemEntity item, LocationEntity location) {
        return productInventoryService.getNetConsumedForLine(
                "PRODUCTION_ORDER_WH_UNIT",
                unit.getId(),
                ProductInventoryService.MOVEMENT_RESERVE_RELEASE,
                item.getProductId(),
                location.getId(),
                item.getColorId(),
                unit.getId()).compareTo(BigDecimal.ZERO) > 0;
    }

    /** La pieza entró a la reserva (al recibirse, o trasladada desde Bodega PT cuando se creó la reserva). */
    private boolean enteredReserve(
            ProductionOrderWarehouseUnitEntity unit, ProductionOrderItemEntity item, LocationEntity reserve) {
        return productInventoryService.hasProductKardexMovement(
                        "PRODUCTION_ORDER_WH_UNIT", unit.getId(), "PRODUCTION_ENTRY",
                        item.getProductId(), reserve.getId(), item.getColorId())
                || productInventoryService.hasProductKardexMovement(
                        "PRODUCTION_ORDER_WH_UNIT", unit.getId(), "RESERVE_TRANSFER_IN",
                        item.getProductId(), reserve.getId(), item.getColorId());
    }

    /**
     * Despacho de un envío de una OPV/OPC de Luis Felipe: sus piezas ya se entregan al vendedor, así que salen
     * de la reserva en ese momento, sin esperar a que alguien cierre la recepción en bodega. Solo salen las
     * piezas de este envío que entraron a la reserva y siguen ahí; nunca el stock de otra orden. No bloquea el
     * despacho: una pieza que no está en la reserva se salta. Idempotente por pieza, igual que el cierre de
     * recepción (que después las encuentra ya entregadas).
     *
     * @param wholeOrder el envío es el documento de toda la orden (envío histórico sin líneas): lleva todas
     *                   las piezas recibidas que aún no salieron
     * @return piezas descargadas de la reserva en esta llamada
     */
    @Transactional(rollbackFor = Exception.class)
    public int releaseReserveForProductShipment(
            Long productionOrderId, Long shipmentId, String shipmentNumber, boolean wholeOrder)
            throws BusinessException, ResourceNotFoundException {
        if (productionOrderId == null || shipmentId == null) {
            return 0;
        }
        ProductionOrderEntity po = productionOrderRepository.findById(productionOrderId).orElse(null);
        if (!isReserveOrder(po)) {
            return 0;
        }
        Long userId = securityUtil.getCurrentUserId();
        // Piezas recibidas después de confirmar el envío: se ligan ahora (las ya ligadas no se repiten).
        markUnitsShippedForProductShipment(productionOrderId, shipmentId, userId);
        if (wholeOrder) {
            LocalDateTime now = LocalDateTime.now();
            for (ProductionOrderWarehouseUnitEntity unit : unitRepository
                    .findByProductionOrderIdOrderByProductionOrderItemIdAscSizeKeyAscUnitSeqAsc(productionOrderId)) {
                if (STATUS_RECEIVED.equals(normalizeReceiptStatus(unit.getReceiptStatus()))
                        && unit.getShippedAt() == null) {
                    unit.setShipmentRefType(REF_PRODUCT_SHIPMENT);
                    unit.setShipmentRefId(shipmentId);
                    unit.setShippedAt(now);
                    unit.setShippedBy(userId);
                    unitRepository.save(unit);
                }
            }
        }
        LocationEntity reserve = productInventoryService.getOrCreateReserveLocation();
        Map<Long, ProductionOrderItemEntity> itemsById = productionOrderItemRepository
                .findByProductionOrderId(productionOrderId).stream()
                .collect(Collectors.toMap(ProductionOrderItemEntity::getId, i -> i, (a, b) -> a));
        String document = shipmentNumber == null || shipmentNumber.isBlank() ? "envío" : shipmentNumber.trim();
        int released = 0;
        for (ProductionOrderWarehouseUnitEntity unit : unitRepository
                .findByProductionOrderIdAndShipmentRefTypeAndShipmentRefId(
                        productionOrderId, REF_PRODUCT_SHIPMENT, shipmentId)) {
            if (!STATUS_RECEIVED.equals(normalizeReceiptStatus(unit.getReceiptStatus()))) {
                continue;
            }
            ProductionOrderItemEntity item = itemsById.get(unit.getProductionOrderItemId());
            if (item == null || item.getProductId() == null) {
                continue;
            }
            if (!enteredReserve(unit, item, reserve) || releasedFrom(unit, item, reserve)) {
                continue;
            }
            String sizeKey = unit.getSizeKey() == null || unit.getSizeKey().isBlank() ? null : unit.getSizeKey();
            if (productInventoryService
                    .getAvailableQuantity(item.getProductId(), reserve.getId(), item.getColorId(), sizeKey)
                    .compareTo(BigDecimal.ONE) < 0) {
                continue;
            }
            productInventoryService.decrementInventory(
                    item.getProductId(),
                    reserve.getId(),
                    item.getColorId(),
                    BigDecimal.ONE,
                    "PRODUCTION_ORDER_WH_UNIT",
                    unit.getId(),
                    po.getCode() + "-WH-UNIT-" + unit.getId(),
                    "Entrega a vendedor al despachar " + document + ": " + unit.getUnitLabel(),
                    sizeKey,
                    ProductInventoryService.MOVEMENT_RESERVE_RELEASE,
                    unit.getId());
            released++;
        }
        return released;
    }

    /**
     * Anular o regresar un envío ya despachado de una OPV/OPC de Luis Felipe: las piezas que salieron de la
     * reserva vuelven a ella (cada una a la ubicación de donde salió). Debe llamarse antes de quitarles la
     * marca del envío.
     *
     * @return piezas devueltas a la reserva
     */
    @Transactional(rollbackFor = Exception.class)
    public int restoreReserveForProductShipment(Long productionOrderId, Long shipmentId, String shipmentNumber)
            throws BusinessException {
        if (productionOrderId == null || shipmentId == null) {
            return 0;
        }
        ProductionOrderEntity po = productionOrderRepository.findById(productionOrderId).orElse(null);
        if (!isReserveOrder(po)) {
            return 0;
        }
        String document = shipmentNumber == null || shipmentNumber.isBlank() ? "envío" : shipmentNumber.trim();
        BigDecimal restored = BigDecimal.ZERO;
        for (ProductionOrderWarehouseUnitEntity unit : unitRepository
                .findByProductionOrderIdAndShipmentRefTypeAndShipmentRefId(
                        productionOrderId, REF_PRODUCT_SHIPMENT, shipmentId)) {
            restored = restored.add(productInventoryService.reverseDispatchOutflows(
                    "PRODUCTION_ORDER_WH_UNIT",
                    unit.getId(),
                    ProductInventoryService.MOVEMENT_RESERVE_RELEASE,
                    po.getCode() + "-WH-UNIT-" + unit.getId(),
                    "Regresa a reserva: " + document + " anulado o regresado: " + unit.getUnitLabel()));
        }
        return restored.intValue();
    }

    @Transactional(rollbackFor = Exception.class)
    public int markUnitsShippedForOnlineSale(Long productionOrderId, Long onlineSaleId, Long userId) {
        List<Long> itemIds = productionOrderItemRepository.findByProductionOrderId(productionOrderId).stream()
                .filter(i -> Objects.equals(i.getOnlineSaleId(), onlineSaleId))
                .map(ProductionOrderItemEntity::getId)
                .collect(Collectors.toList());
        if (itemIds.isEmpty()) {
            return 0;
        }
        List<ProductionOrderWarehouseUnitEntity> units = unitRepository.findByProductionOrderIdAndProductionOrderItemIdIn(
                productionOrderId, itemIds);
        LocalDateTime now = LocalDateTime.now();
        int count = 0;
        for (ProductionOrderWarehouseUnitEntity unit : units) {
            if (STATUS_RECEIVED.equals(normalizeReceiptStatus(unit.getReceiptStatus())) && unit.getShippedAt() == null) {
                unit.setShipmentRefType(REF_ONLINE_SALE);
                unit.setShipmentRefId(onlineSaleId);
                unit.setShippedAt(now);
                unit.setShippedBy(userId);
                unitRepository.save(unit);
                count++;
            }
        }
        return count;
    }

    @Transactional(rollbackFor = Exception.class)
    public void validateUnitsReadyForProductShipment(Long productionOrderId, Long shipmentId)
            throws BusinessException, ResourceNotFoundException {
        ProductionOrderEntity po = productionOrderRepository.findById(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", productionOrderId));
        ensureUnitsForOrder(po);
        List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentId(shipmentId);
        if (details.isEmpty()) {
            throw new BusinessException("El envío no tiene productos.");
        }
        Map<Long, ProductionOrderItemEntity> itemsById = productionOrderItemRepository.findByProductionOrderId(productionOrderId)
                .stream()
                .collect(Collectors.toMap(ProductionOrderItemEntity::getId, i -> i, (a, b) -> a));
        for (ProductShipmentDetailEntity detail : details) {
            String sizeKey = normalizeUnitSizeKey(detail.getSizeLabel());
            int needed = detail.getQuantity() != null ? detail.getQuantity().intValue() : 0;
            if (needed <= 0) {
                continue;
            }
            List<ProductionOrderItemEntity> matchingItems = itemsById.values().stream()
                    .filter(i -> Objects.equals(i.getProductId(), detail.getProductId()))
                    .filter(i -> Objects.equals(i.getColorId(), detail.getColorId()))
                    .collect(Collectors.toList());
            int available = countAvailableForShipmentLine(matchingItems, sizeKey);
            if (available < needed) {
                throw new BusinessException(buildInsufficientPtUnitsForShipmentMessage(
                        detail.getProductId(), sizeKey, available, needed, matchingItems));
            }
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public int markUnitsShippedForProductShipment(Long productionOrderId, Long shipmentId, Long userId) {
        List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentId(shipmentId);
        Map<Long, ProductionOrderItemEntity> itemsById = productionOrderItemRepository.findByProductionOrderId(productionOrderId)
                .stream()
                .collect(Collectors.toMap(ProductionOrderItemEntity::getId, i -> i, (a, b) -> a));
        LocalDateTime now = LocalDateTime.now();
        // Piezas ya ligadas a este envío (al confirmarlo): cuentan para su línea y no se marcan otras de más
        // si se vuelve a llamar al despachar.
        List<ProductionOrderWarehouseUnitEntity> alreadyLinked = unitRepository
                .findByProductionOrderIdAndShipmentRefTypeAndShipmentRefId(
                        productionOrderId, REF_PRODUCT_SHIPMENT, shipmentId);
        Set<Long> countedLinked = new HashSet<>();
        int count = 0;
        for (ProductShipmentDetailEntity detail : details) {
            List<ProductionOrderItemEntity> matchingItems = itemsById.values().stream()
                    .filter(i -> Objects.equals(i.getProductId(), detail.getProductId()))
                    .filter(i -> Objects.equals(i.getColorId(), detail.getColorId()))
                    .collect(Collectors.toList());
            if (matchingItems.isEmpty()) {
                continue;
            }
            String sizeKey = normalizeUnitSizeKey(detail.getSizeLabel());
            int needed = detail.getQuantity() != null ? detail.getQuantity().intValue() : 0;
            for (ProductionOrderWarehouseUnitEntity linked : alreadyLinked) {
                if (needed <= 0) {
                    break;
                }
                if (countedLinked.contains(linked.getId())) {
                    continue;
                }
                ProductionOrderItemEntity linkedItem = matchingItems.stream()
                        .filter(i -> Objects.equals(i.getId(), linked.getProductionOrderItemId()))
                        .findFirst()
                        .orElse(null);
                if (linkedItem == null || !unitMatchesShipmentSize(linkedItem, linked, sizeKey)) {
                    continue;
                }
                countedLinked.add(linked.getId());
                needed--;
            }
            for (ProductionOrderItemEntity item : matchingItems) {
                List<ProductionOrderWarehouseUnitEntity> candidates = unitRepository
                        .findByProductionOrderItemIdOrderBySizeKeyAscUnitSeqAsc(item.getId())
                        .stream()
                        .filter(u -> STATUS_RECEIVED.equals(normalizeReceiptStatus(u.getReceiptStatus())))
                        .filter(u -> u.getShippedAt() == null)
                        .filter(u -> unitMatchesShipmentSize(item, u, sizeKey))
                        .collect(Collectors.toList());
                for (ProductionOrderWarehouseUnitEntity unit : candidates) {
                    if (needed <= 0) {
                        break;
                    }
                    unit.setShipmentRefType(REF_PRODUCT_SHIPMENT);
                    unit.setShipmentRefId(shipmentId);
                    unit.setShippedAt(now);
                    unit.setShippedBy(userId);
                    unitRepository.save(unit);
                    count++;
                    needed--;
                }
            }
        }
        return count;
    }

    /**
     * Quita marcas de despacho de piezas PT vinculadas a una venta online (anular envío OPL).
     */
    @Transactional(rollbackFor = Exception.class)
    public int clearUnitsShippedForOnlineSale(Long productionOrderId, Long onlineSaleId) {
        if (productionOrderId == null || onlineSaleId == null) {
            return 0;
        }
        List<ProductionOrderWarehouseUnitEntity> units = unitRepository
                .findByProductionOrderIdAndShipmentRefTypeAndShipmentRefId(
                        productionOrderId, REF_ONLINE_SALE, onlineSaleId);
        int count = 0;
        for (ProductionOrderWarehouseUnitEntity unit : units) {
            unit.setShipmentRefType(null);
            unit.setShipmentRefId(null);
            unit.setShippedAt(null);
            unit.setShippedBy(null);
            unitRepository.save(unit);
            count++;
        }
        return count;
    }

    /**
     * Revierte marcas de envío en piezas PT al anular un envío confirmado (antes de SENT).
     */
    @Transactional(rollbackFor = Exception.class)
    public int clearUnitsShippedForProductShipment(Long productionOrderId, Long shipmentId) {
        if (productionOrderId == null || shipmentId == null) {
            return 0;
        }
        List<ProductionOrderWarehouseUnitEntity> units = unitRepository
                .findByProductionOrderIdAndShipmentRefTypeAndShipmentRefId(
                        productionOrderId, REF_PRODUCT_SHIPMENT, shipmentId);
        int count = 0;
        for (ProductionOrderWarehouseUnitEntity unit : units) {
            unit.setShipmentRefType(null);
            unit.setShipmentRefId(null);
            unit.setShippedAt(null);
            unit.setShippedBy(null);
            unitRepository.save(unit);
            count++;
        }
        return count;
    }

    private void receiveSingleUnit(
            ProductionOrderEntity po,
            ProductionOrderItemEntity item,
            ProductEntity product,
            ProductionOrderWarehouseUnitEntity unit,
            LocationEntity bodega,
            Long userId,
            LocalDateTime now
    ) throws BusinessException, ResourceNotFoundException {
        receiveSingleUnit(po, item, product, unit, bodega, userId, now, null);
    }

    /** {@code forcedTarget}: bodega elegida al anular la venta; null = la que corresponde por regla. */
    private void receiveSingleUnit(
            ProductionOrderEntity po,
            ProductionOrderItemEntity item,
            ProductEntity product,
            ProductionOrderWarehouseUnitEntity unit,
            LocationEntity bodega,
            Long userId,
            LocalDateTime now,
            LocationEntity forcedTarget
    ) throws BusinessException, ResourceNotFoundException {
        if (item.getProductId() == null) {
            throw new BusinessException("La pieza no tiene producto válido para inventario.");
        }
        String sizeKey = resolveReceiptSizeKey(item, unit, product);
        if (CinchoProductUtils.isFossCinchoProduct(product) && (sizeKey == null || sizeKey.isBlank())) {
            throw new BusinessException(
                    "La pieza " + unit.getUnitLabel()
                            + " es cincho FOSS sin talla. Indique la talla en la venta/OP antes de recibir en bodega.");
        }
        // Persistir talla resuelta para no volver a fallar en siguientes movimientos.
        if ((unit.getSizeKey() == null || unit.getSizeKey().isBlank()) && sizeKey != null && !sizeKey.isBlank()) {
            unit.setSizeKey(sizeKey);
        }

        String receiptRefNumber = po.getCode() + "-WH-UNIT-" + unit.getId();
        // OPV/OPC de Luis Felipe ya están vendidas: entran a la reserva y no a Bodega PT.
        // La pieza de una venta en línea ya anulada o devuelta no tiene a quién despacharse: es stock
        // libre que vuelve por una anulación, así que entra a Devoluciones.
        boolean closedSale = isClosedOnlineSale(item.getOnlineSaleId());
        // OPI (orden interna): la pieza se hizo para un colaborador y el ENVI interno sale solo de Devoluciones.
        boolean internalOpi = "INTERNA".equalsIgnoreCase(po.getOrderType() == null ? "" : po.getOrderType().trim());
        LocationEntity target = forcedTarget != null ? forcedTarget
                : (isReserveOrder(po)
                        ? productInventoryService.getOrCreateReserveLocation()
                        : ((closedSale || internalOpi) ? returnsWarehouseLocator.find().orElse(bodega) : bodega));
        boolean toReturns = !Objects.equals(target.getId(), bodega.getId());
        boolean alreadyRecorded = productInventoryService.hasProductKardexMovement(
                "PRODUCTION_ORDER_WH_UNIT",
                unit.getId(),
                "PRODUCTION_ENTRY",
                item.getProductId(),
                target.getId(),
                item.getColorId(),
                receiptRefNumber);

        if (!alreadyRecorded) {
            BigDecimal before = productInventoryService
                    .getInventoryByProductAndLocationAndColor(item.getProductId(), target.getId(), item.getColorId())
                    .getQuantity();
            productInventoryService.incrementInventory(
                    item.getProductId(),
                    target.getId(),
                    item.getColorId(),
                    BigDecimal.ONE,
                    null,
                    "PRODUCTION_ORDER_WH_UNIT",
                    unit.getId(),
                    receiptRefNumber,
                    closedSale ? (toReturns ? "Ingreso pieza de venta anulada a Devoluciones"
                                    : "Ingreso pieza de venta anulada a Bodega PT")
                            : (internalOpi ? "Ingreso pieza OPI a Devoluciones" : "Ingreso pieza bodega PT"),
                    sizeKey != null && !sizeKey.isBlank() ? sizeKey : null
            );
            BigDecimal after = productInventoryService
                    .getInventoryByProductAndLocationAndColor(item.getProductId(), target.getId(), item.getColorId())
                    .getQuantity();
            productInventoryService.recordMovement(
                    item.getProductId(),
                    target.getId(),
                    item.getColorId(),
                    "PRODUCTION_ENTRY",
                    BigDecimal.ONE,
                    before,
                    after,
                    null,
                    "PRODUCTION_ORDER_WH_UNIT",
                    unit.getId(),
                    receiptRefNumber,
                    "Recepción pieza " + unit.getUnitLabel(),
                    // Con la talla, el kardex por talla del cincho cuadra con su entrada.
                    sizeKey != null && !sizeKey.isBlank() ? sizeKey : null,
                    null
            );
        }
        unit.setReceiptStatus(STATUS_RECEIVED);
        unit.setRejectionReason(null);
        unit.setReceivedAt(now);
        unit.setReceivedBy(userId);
        dischargeIfSaleAlreadyShipped(po, item, unit, target, bodega, sizeKey, userId, now);
        unitRepository.save(unit);
    }

    /**
     * El envío a cliente pudo despacharse antes de que esta pieza llegara a Bodega PT (el despacho no se
     * bloquea por piezas pendientes y por eso no descontó nada). Al llegar, la pieza ya está vendida y
     * enviada: se descuenta en ese momento y queda en el kardex el motivo, para que no sobre en Bodega PT.
     * Idempotente por pieza (misma referencia que el despacho normal).
     */
    private void dischargeIfSaleAlreadyShipped(
            ProductionOrderEntity po,
            ProductionOrderItemEntity item,
            ProductionOrderWarehouseUnitEntity unit,
            LocationEntity target,
            LocationEntity bodega,
            String sizeKey,
            Long userId,
            LocalDateTime now) throws BusinessException {
        Long saleId = item.getOnlineSaleId();
        // Solo piezas que entraron a Bodega PT (no reserva LF, no anuladas, no OPI) y no enviadas aún.
        if (saleId == null || unit.getShippedAt() != null || !Objects.equals(target.getId(), bodega.getId())
                || isReserveOrder(po)) {
            return;
        }
        OnlineSaleEntity sale = onlineSaleRepository.findById(saleId).orElse(null);
        if (sale == null || sale.getStatus() == null) {
            return;
        }
        String status = sale.getStatus().trim();
        if (!"ENVIADO".equals(status) && !"ENTREGADO".equals(status)) {
            return;
        }
        // Si «Preparar envío» ya sacó esta pieza del inventario, ya está descontada. En una venta mixta lo
        // preparado es solo la línea de inventario: la pieza producida no queda cubierta y sí se descuenta.
        Map<Long, BigDecimal> fromStockByProduct = new HashMap<>();
        for (OnlineSaleItemEntity saleItem : onlineSaleItemRepository.findByOnlineSaleIdOrderByIdAsc(saleId)) {
            if (saleItem.getProductId() != null && saleItem.getFulfillmentRoute() != null
                    && "DISPATCH".equalsIgnoreCase(saleItem.getFulfillmentRoute().trim())) {
                int qty = saleItem.getQuantity() != null ? saleItem.getQuantity() : 1;
                if (qty > 0) {
                    fromStockByProduct.merge(saleItem.getProductId(), BigDecimal.valueOf(qty), BigDecimal::add);
                }
            }
        }
        if (productInventoryService.producedUnitsCoveredByPrepare(saleId, fromStockByProduct)
                .getOrDefault(item.getProductId(), BigDecimal.ZERO).compareTo(BigDecimal.ONE) >= 0) {
            return;
        }
        String ref = sale.getShipmentNumber() != null && !sale.getShipmentNumber().isBlank()
                ? sale.getShipmentNumber() : sale.getSaleNumber();
        String description = "Despacho venta en línea " + (ref != null ? ref : "#" + saleId)
                + " · la pieza " + unit.getUnitLabel() + " llegó a Bodega PT después de despachar el envío; "
                + "se descuenta al recibirla para que no sobre en inventario";
        productInventoryService.decrementFromDispatchWarehouses(
                item.getProductId(),
                item.getColorId(),
                sizeKey != null && !sizeKey.isBlank() ? sizeKey : null,
                BigDecimal.ONE,
                ProductInventoryService.MOVEMENT_ONLINE_SALE_DISPATCH,
                saleId,
                ref,
                description,
                ProductInventoryService.MOVEMENT_ONLINE_SALE_DISPATCH,
                unit.getId(),
                ProductInventoryService.DispatchSource.PT_FIRST);
        unit.setShipmentRefType(REF_ONLINE_SALE);
        unit.setShipmentRefId(saleId);
        unit.setShippedAt(now);
        unit.setShippedBy(userId);
    }

    /**
     * Talla efectiva para ingreso a inventario: pieza, talla única del ítem, la línea de venta
     * enlazada y, al final, producto + color de la venta.
     */
    private String resolveReceiptSizeKey(
            ProductionOrderItemEntity item,
            ProductionOrderWarehouseUnitEntity unit,
            ProductEntity product
    ) {
        String fromUnit = normalizeUnitSizeKey(unit != null ? unit.getSizeKey() : null);
        if (!fromUnit.isEmpty()) {
            return fromUnit;
        }

        Map<String, Integer> breakdown = expectedUnitsBySize(item);
        List<String> sizes = breakdown.keySet().stream()
                .filter(k -> k != null && !k.isBlank())
                .distinct()
                .collect(Collectors.toList());
        if (sizes.size() == 1) {
            return sizes.get(0);
        }

        String fromLinkedLine = sizeFromLinkedSaleLine(item);
        if (!fromLinkedLine.isEmpty()) {
            return fromLinkedLine;
        }

        if (item.getOnlineSaleId() != null) {
            List<OnlineSaleItemEntity> saleItems =
                    onlineSaleItemRepository.findByOnlineSaleIdOrderByIdAsc(item.getOnlineSaleId());
            List<String> saleSizes = (saleItems == null ? List.<OnlineSaleItemEntity>of() : saleItems).stream()
                    .filter(si -> Objects.equals(si.getProductId(), item.getProductId()))
                    .filter(si -> Objects.equals(si.getColorId(), item.getColorId())
                            || (si.getColorId() == null && item.getColorId() == null))
                    .map(OnlineSaleItemEntity::getSize)
                    .map(this::normalizeUnitSizeKey)
                    .filter(s -> !s.isEmpty())
                    .distinct()
                    .collect(Collectors.toList());
            if (saleSizes.size() == 1) {
                return saleSizes.get(0);
            }
            // Si la venta tiene una sola talla en todas sus líneas del mismo producto.
            List<String> anySaleSizes = (saleItems == null ? List.<OnlineSaleItemEntity>of() : saleItems).stream()
                    .filter(si -> Objects.equals(si.getProductId(), item.getProductId()))
                    .map(OnlineSaleItemEntity::getSize)
                    .map(this::normalizeUnitSizeKey)
                    .filter(s -> !s.isEmpty())
                    .distinct()
                    .collect(Collectors.toList());
            if (anySaleSizes.size() == 1) {
                return anySaleSizes.get(0);
            }
            return onlineSaleRepository.findById(item.getOnlineSaleId())
                    .map(OnlineSaleEntity::getSize)
                    .map(this::normalizeUnitSizeKey)
                    .filter(s -> !s.isEmpty())
                    .orElse("");
        }

        // No forzar talla inventada en FOSS; el caller valida.
        if (product != null && CinchoProductUtils.isFossCinchoProduct(product)) {
            return "";
        }
        return "";
    }

    /** Talla de la línea de venta enlazada. Distingue dos tallas del mismo cincho y color. */
    private String sizeFromLinkedSaleLine(ProductionOrderItemEntity item) {
        if (item == null || item.getOnlineSaleItemId() == null) {
            return "";
        }
        return onlineSaleItemRepository.findById(item.getOnlineSaleItemId())
                .map(OnlineSaleItemEntity::getSize)
                .map(this::normalizeUnitSizeKey)
                .orElse("");
    }

    private void syncItemReceivedQty(ProductionOrderItemEntity item) {
        List<ProductionOrderWarehouseUnitEntity> itemUnits = unitRepository
                .findByProductionOrderItemIdOrderBySizeKeyAscUnitSeqAsc(item.getId());
        int received = (int) itemUnits.stream()
                .filter(u -> STATUS_RECEIVED.equals(normalizeReceiptStatus(u.getReceiptStatus())))
                .count();
        item.setWarehouseReceivedQty(received);
    }

    @Transactional(rollbackFor = Exception.class)
    public void ensureUnitsForOrder(ProductionOrderEntity po) {
        List<ProductionOrderItemEntity> items = productionOrderItemRepository.findByProductionOrderId(po.getId());
        for (ProductionOrderItemEntity item : items) {
            reconcileUnitsForItem(po, item);
        }
    }

    private void generateUnitsForItem(ProductionOrderEntity po, ProductionOrderItemEntity item) {
        Map<String, Integer> sizeBreakdown = parseSizesToIntMap(item.getSizesData());
        List<ProductionOrderWarehouseUnitEntity> toSave = new ArrayList<>();
        String colorName = resolveColorName(item.getColorId());
        int globalIndex = 0;

        if (!sizeBreakdown.isEmpty()) {
            for (Map.Entry<String, Integer> entry : sizeBreakdown.entrySet()) {
                String sizeKey = normalizeUnitSizeKey(entry.getKey());
                int qty = entry.getValue() != null ? Math.max(0, entry.getValue()) : 0;
                for (int seq = 1; seq <= qty; seq++) {
                    globalIndex++;
                    toSave.add(buildUnit(po, item, globalIndex, colorName, sizeKey, seq));
                }
            }
        } else {
            int qty = item.getQuantity() != null ? Math.max(0, item.getQuantity()) : 0;
            for (int seq = 1; seq <= qty; seq++) {
                globalIndex++;
                toSave.add(buildUnit(po, item, globalIndex, colorName, "", seq));
            }
        }
        if (!toSave.isEmpty()) {
            unitRepository.saveAll(toSave);
        }
    }

    private ProductionOrderWarehouseUnitEntity buildUnit(
            ProductionOrderEntity po,
            ProductionOrderItemEntity item,
            int globalIndex,
            String colorName,
            String sizeKey,
            int unitSeq
    ) {
        ProductEntity product = item.getProductId() != null
                ? productRepository.findById(item.getProductId()).orElse(null)
                : null;
        StringBuilder label = new StringBuilder("#").append(globalIndex);
        if (colorName != null && !colorName.isBlank()) {
            label.append(" · ").append(colorName);
        }
        if (sizeKey != null && !sizeKey.isBlank()) {
            label.append(" · Talla ").append(sizeKey);
        }
        if (product != null && product.getCode() != null) {
            label.append(" · ").append(product.getCode());
        }
        return ProductionOrderWarehouseUnitEntity.builder()
                .productionOrderId(po.getId())
                .productionOrderItemId(item.getId())
                .unitLabel(label.toString())
                .colorId(item.getColorId())
                .sizeKey(sizeKey != null ? sizeKey : "")
                .unitSeq(unitSeq)
                .receiptStatus(STATUS_PENDING)
                .build();
    }

    private Map<String, Integer> parseSizesToIntMap(String sizesData) {
        Map<String, Integer> result = new LinkedHashMap<>();
        ProductInventorySizesJson.parse(sizesData).forEach((k, v) -> {
            if (v != null && v.compareTo(BigDecimal.ZERO) > 0) {
                result.put(k, v.intValue());
            }
        });
        return result;
    }

    private WarehouseWorkspaceResponse.Summary buildSummary(ProductionOrderEntity po, List<ProductionOrderWarehouseUnitEntity> units) {
        int pending = 0;
        int received = 0;
        int rejected = 0;
        int shipped = 0;
        for (ProductionOrderWarehouseUnitEntity u : units) {
            String st = normalizeReceiptStatus(u.getReceiptStatus());
            if (STATUS_RECEIVED.equals(st)) {
                received++;
            } else if (STATUS_REJECTED.equals(st)) {
                rejected++;
            } else {
                pending++;
            }
            if (u.getShippedAt() != null) {
                shipped++;
            }
        }
        return WarehouseWorkspaceResponse.Summary.builder()
                .totalUnits(units.size())
                .pendingUnits(pending)
                .receivedUnits(received)
                .rejectedUnits(rejected)
                .shippedUnits(shipped)
                .complete(isReceiptComplete(units.size(), received))
                .receiptClosed(po.getWarehouseReceiptClosedAt() != null)
                .warehouseReceiptClosedAt(po.getWarehouseReceiptClosedAt())
                .build();
    }

    private WarehouseUnitResponse toUnitResponse(ProductionOrderWarehouseUnitEntity unit, ProductionOrderItemEntity item) {
        ProductEntity product = item != null && item.getProductId() != null
                ? productRepository.findById(item.getProductId()).orElse(null)
                : null;
        return WarehouseUnitResponse.builder()
                .id(unit.getId())
                .productionOrderId(unit.getProductionOrderId())
                .productionOrderItemId(unit.getProductionOrderItemId())
                .unitLabel(unit.getUnitLabel())
                .productId(item != null ? item.getProductId() : null)
                .productCode(product != null ? product.getCode() : null)
                .productName(product != null ? product.getName() : null)
                .colorId(unit.getColorId())
                .colorName(resolveColorName(unit.getColorId()))
                .sizeKey(unit.getSizeKey())
                .unitSeq(unit.getUnitSeq())
                .receiptStatus(normalizeReceiptStatus(unit.getReceiptStatus()))
                .rejectionReason(unit.getRejectionReason())
                .receivedAt(unit.getReceivedAt())
                .shipmentRefType(unit.getShipmentRefType())
                .shipmentRefId(unit.getShipmentRefId())
                .shippedAt(unit.getShippedAt())
                .shipped(unit.getShippedAt() != null)
                .build();
    }

    private String resolveColorName(Long colorId) {
        if (colorId == null) {
            return "";
        }
        return colorRepository.findById(colorId).map(ColorEntity::getName).orElse("");
    }

    private int countAvailableForShipmentLine(List<ProductionOrderItemEntity> matchingItems, String shipmentSizeKey) {
        int available = 0;
        for (ProductionOrderItemEntity item : matchingItems) {
            available += (int) unitRepository.findByProductionOrderItemIdOrderBySizeKeyAscUnitSeqAsc(item.getId())
                    .stream()
                    .filter(u -> STATUS_RECEIVED.equals(normalizeReceiptStatus(u.getReceiptStatus())))
                    .filter(u -> u.getShippedAt() == null)
                    .filter(u -> unitMatchesShipmentSize(item, u, shipmentSizeKey))
                    .count();
        }
        return available;
    }

    /** Misma clave que {@link ProductDistributionService#normalizeSize} y {@link CinchoSizeKeys#normalize}. */
    private String normalizeUnitSizeKey(String size) {
        return CinchoSizeKeys.normalize(size);
    }

    /**
     * Coincide talla del envío con la pieza.
     * Sin talla en el envío solo marca piezas sin talla (un parcial no debe llevarse todas las tallas).
     * Piezas sin size_key sí cuentan si el ítem solo tiene esa talla en sizes_data.
     */
    private boolean unitMatchesShipmentSize(
            ProductionOrderItemEntity item,
            ProductionOrderWarehouseUnitEntity unit,
            String shipmentSizeKey) {
        String required = normalizeUnitSizeKey(shipmentSizeKey);
        String unitSize = normalizeUnitSizeKey(unit.getSizeKey());
        if (required.isEmpty()) {
            return unitSize.isEmpty();
        }
        if (required.equals(unitSize)) {
            return true;
        }
        if (!unitSize.isEmpty()) {
            return false;
        }
        Map<String, Integer> breakdown = expectedUnitsBySize(item);
        if (breakdown.isEmpty()) {
            return true;
        }
        return breakdown.size() == 1 && breakdown.containsKey(required);
    }

    private Map<String, Integer> expectedUnitsBySize(ProductionOrderItemEntity item) {
        Map<String, Integer> raw = parseSizesToIntMap(item.getSizesData());
        Map<String, Integer> expected = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : raw.entrySet()) {
            String key = normalizeUnitSizeKey(entry.getKey());
            int qty = entry.getValue() != null ? Math.max(0, entry.getValue()) : 0;
            if (qty > 0) {
                expected.merge(key, qty, Integer::sum);
            }
        }
        if (expected.isEmpty()) {
            int qty = item.getQuantity() != null ? Math.max(0, item.getQuantity()) : 0;
            if (qty > 0) {
                expected.put("", qty);
            }
        }
        return expected;
    }

    private void reconcileUnitsForItem(ProductionOrderEntity po, ProductionOrderItemEntity item) {
        List<ProductionOrderWarehouseUnitEntity> existing = unitRepository
                .findByProductionOrderItemIdOrderBySizeKeyAscUnitSeqAsc(item.getId());
        Map<String, Integer> expected = expectedUnitsBySize(item);
        if (existing.isEmpty()) {
            generateUnitsForItem(po, item);
            return;
        }
        if (!needsUnitResync(existing, expected)) {
            return;
        }
        boolean anyAccounted = existing.stream()
                .anyMatch(u -> !STATUS_PENDING.equals(normalizeReceiptStatus(u.getReceiptStatus()))
                        || u.getShippedAt() != null);
        if (anyAccounted) {
            adjustUnitsKeepingAccounted(po, item, existing, expected);
            return;
        }
        unitRepository.deleteAll(existing);
        // El id es IDENTITY: cada INSERT sale en el acto y el DELETE espera al flush. Sin este flush las
        // piezas nuevas chocan con las viejas en uq_po_wh_unit_item_size_seq (misma talla y correlativo)
        // y la bodega da «restricciones de integridad de datos» al abrir o recibir la orden.
        unitRepository.flush();
        generateUnitsForItem(po, item);
    }

    /**
     * La orden cambió de cantidad o tallas después de recibir parte de las piezas: no se puede regenerar
     * todo, así que se ajusta por talla. Faltan piezas → se agregan con el siguiente correlativo. Sobran →
     * se quitan solo las pendientes sin enviar (las de correlativo más alto); las recibidas, rechazadas o
     * enviadas no se tocan.
     */
    private void adjustUnitsKeepingAccounted(
            ProductionOrderEntity po,
            ProductionOrderItemEntity item,
            List<ProductionOrderWarehouseUnitEntity> existing,
            Map<String, Integer> expected) {
        Map<String, List<ProductionOrderWarehouseUnitEntity>> bySize = new LinkedHashMap<>();
        for (ProductionOrderWarehouseUnitEntity unit : existing) {
            bySize.computeIfAbsent(normalizeUnitSizeKey(unit.getSizeKey()), k -> new ArrayList<>()).add(unit);
        }
        // Piezas viejas sin talla y la orden ya desglosa tallas: no hay forma segura de repartirlas.
        if (bySize.containsKey("") && !expected.containsKey("")) {
            return;
        }
        Set<String> sizes = new LinkedHashSet<>(expected.keySet());
        sizes.addAll(bySize.keySet());

        List<ProductionOrderWarehouseUnitEntity> toDelete = new ArrayList<>();
        Map<String, Integer> toAdd = new LinkedHashMap<>();
        for (String size : sizes) {
            List<ProductionOrderWarehouseUnitEntity> units = bySize.getOrDefault(size, List.of());
            int want = expected.getOrDefault(size, 0);
            if (units.size() > want) {
                units.stream()
                        .filter(u -> STATUS_PENDING.equals(normalizeReceiptStatus(u.getReceiptStatus())))
                        .filter(u -> u.getShippedAt() == null)
                        .sorted(Comparator.comparing(
                                (ProductionOrderWarehouseUnitEntity u) -> u.getUnitSeq() == null ? 0 : u.getUnitSeq())
                                .reversed())
                        .limit(units.size() - want)
                        .forEach(toDelete::add);
            } else if (units.size() < want) {
                toAdd.put(size, want - units.size());
            }
        }
        if (toDelete.isEmpty() && toAdd.isEmpty()) {
            return;
        }
        if (!toDelete.isEmpty()) {
            unitRepository.deleteAll(toDelete);
            unitRepository.flush();
        }
        if (toAdd.isEmpty()) {
            return;
        }
        String colorName = resolveColorName(item.getColorId());
        int globalIndex = existing.size() - toDelete.size();
        List<ProductionOrderWarehouseUnitEntity> toSave = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : toAdd.entrySet()) {
            int maxSeq = bySize.getOrDefault(entry.getKey(), List.of()).stream()
                    .map(ProductionOrderWarehouseUnitEntity::getUnitSeq)
                    .filter(Objects::nonNull)
                    .mapToInt(Integer::intValue)
                    .max()
                    .orElse(0);
            for (int i = 1; i <= entry.getValue(); i++) {
                globalIndex++;
                toSave.add(buildUnit(po, item, globalIndex, colorName, entry.getKey(), maxSeq + i));
            }
        }
        unitRepository.saveAll(toSave);
    }

    private boolean needsUnitResync(
            List<ProductionOrderWarehouseUnitEntity> existing,
            Map<String, Integer> expected) {
        long expectedTotal = expected.values().stream().mapToInt(Integer::intValue).sum();
        if (existing.size() != expectedTotal) {
            return true;
        }
        Map<String, Long> actual = existing.stream()
                .collect(Collectors.groupingBy(
                        u -> normalizeUnitSizeKey(u.getSizeKey()),
                        Collectors.counting()));
        Map<String, Long> expectedCounts = new LinkedHashMap<>();
        for (Map.Entry<String, Integer> entry : expected.entrySet()) {
            expectedCounts.put(entry.getKey(), entry.getValue().longValue());
        }
        if (actual.equals(expectedCounts)) {
            return false;
        }
        // Piezas creadas sin talla pero el ítem ya tiene desglose por talla: no borrar al abrir bodega.
        if (actual.size() == 1 && actual.containsKey("") && expectedCounts.size() == 1) {
            return false;
        }
        return true;
    }

    private String buildInsufficientPtUnitsForShipmentMessage(
            Long productId,
            String sizeKey,
            int available,
            int needed,
            List<ProductionOrderItemEntity> matchingItems) {
        final String fallbackLabel = "producto " + productId;
        String productLabel = fallbackLabel;
        if (productId != null) {
            productLabel = productRepository.findById(productId)
                    .map(p -> p.getCode() != null && !p.getCode().isBlank() ? p.getCode() : fallbackLabel)
                    .orElse(fallbackLabel);
        }
        String normalizedSize = normalizeUnitSizeKey(sizeKey);
        String sizePart = normalizedSize.isEmpty() ? "" : " talla " + normalizedSize;
        int receivedOtherSize = 0;
        int pendingForSize = 0;
        for (ProductionOrderItemEntity item : matchingItems) {
            for (ProductionOrderWarehouseUnitEntity unit : unitRepository
                    .findByProductionOrderItemIdOrderBySizeKeyAscUnitSeqAsc(item.getId())) {
                if (unit.getShippedAt() != null) {
                    continue;
                }
                String status = normalizeReceiptStatus(unit.getReceiptStatus());
                if (STATUS_RECEIVED.equals(status) && !unitMatchesShipmentSize(item, unit, normalizedSize)) {
                    receivedOtherSize++;
                } else if (STATUS_PENDING.equals(status) && unitMatchesShipmentSize(item, unit, normalizedSize)) {
                    pendingForSize++;
                }
            }
        }
        StringBuilder hint = new StringBuilder();
        if (receivedOtherSize > 0) {
            hint.append(" Hay ").append(receivedOtherSize)
                    .append(" pieza(s) recibida(s) con otra talla o sin talla en el registro; verifique en Bodega PT.");
        }
        if (pendingForSize > 0) {
            hint.append(" Faltan marcar como recibidas ").append(pendingForSize)
                    .append(" pieza(s) de").append(sizePart).append(".");
        }
        return "No se puede confirmar el envío: en Bodega PT hay " + available
                + " pieza(s) marcada(s) como recibida(s) y sin despachar de " + productLabel
                + sizePart + ", pero el envío requiere " + needed + "."
                + hint
                + " Reciba las piezas correctas en Bodega PT (cada talla por separado) antes de confirmar."
                + " No es un fallo de stock en inventario general.";
    }

    private String normalizeReceiptStatus(String value) {
        if (value == null || value.isBlank()) {
            return STATUS_PENDING;
        }
        String n = value.trim().toUpperCase(Locale.ROOT);
        if (STATUS_RECEIVED.equals(n) || STATUS_REJECTED.equals(n)) {
            return n;
        }
        return STATUS_PENDING;
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String t = value.trim();
        return t.isEmpty() ? null : t;
    }

    private LocationEntity getFinishedGoodsLocation() throws BusinessException {
        Optional<InventoryLocationTypeEntity> bodegaType = inventoryLocationTypeRepository.findByCodeAndIsActiveTrue("BODEGA_PT");
        if (bodegaType.isEmpty()) {
            throw new BusinessException("No existe el tipo de ubicacion BODEGA_PT.");
        }
        return locationRepository.findAll().stream()
                .filter(loc -> bodegaType.get().getCode().equalsIgnoreCase(loc.getCode()))
                .findFirst()
                .orElseThrow(() -> new BusinessException("No existe una ubicacion configurada para BODEGA_PT."));
    }

    private void createReprocessTask(
            ProductionOrderEntity po,
            ProductionOrderItemEntity item,
            ProductEntity product,
            int rejectedQty,
            String rejectionReason
    ) throws BusinessException {
        String taskCode = generateTaskCode();
        String colorName = resolveColorName(item.getColorId());
        double estimated = (product != null && product.getPrdTime() != null && product.getPrdTime() > 0)
                ? product.getPrdTime() * rejectedQty
                : Math.max(0.25, rejectedQty * 0.25);

        TaskEntity task = TaskEntity.builder()
                .code(taskCode)
                .productionOrderId(po.getId())
                .productionOrderCode(po.getCode())
                .productionOrderItemId(item.getId())
                .productId(item.getProductId())
                .productCode(product != null ? product.getCode() : null)
                .productName(product != null ? product.getName() : null)
                .colorId(item.getColorId())
                .colorName(colorName)
                .quantity(rejectedQty)
                .estimatedHours(Math.round(estimated * 100.0) / 100.0)
                .deliveryDate(po.getDeliveryDate())
                .priority(1)
                .status("PENDING")
                .observations("REPROCESO por rechazo en bodega PT: " + rejectionReason)
                .build();
        TaskEntity savedTask = taskRepository.save(task);

        boolean requiresMaterials = product == null || !Boolean.FALSE.equals(product.getRequiresMaterials());
        taskItemRepository.save(TaskItemEntity.builder()
                .taskId(savedTask.getId())
                .productionOrderItemId(item.getId())
                .productId(item.getProductId())
                .productCode(product != null ? product.getCode() : null)
                .productName(product != null ? product.getName() : null)
                .colorId(item.getColorId())
                .colorName(colorName)
                .quantity(rejectedQty)
                .estimatedHours(Math.round(estimated * 100.0) / 100.0)
                .observations("REPROCESO por rechazo en bodega PT")
                .leatherDelivered(false)
                .materialsDelivered(!requiresMaterials)
                .materialsDeliveredAt(!requiresMaterials ? LocalDateTime.now() : null)
                .build());
    }

    private String generateTaskCode() throws BusinessException {
        String documentType = "TASK";
        String series = "TK";
        DocumentSeriesEntity seriesEntity = documentSeriesRepository
                .findByDocumentTypeAndSeriesForUpdate(documentType, series)
                .orElseGet(() -> documentSeriesRepository.save(DocumentSeriesEntity.builder()
                        .documentType(documentType)
                        .series(series)
                        .currentCorrelative(0L)
                        .status("active")
                        .description("Serie automática para tareas")
                        .build()));
        documentSeriesRepository.incrementCorrelative(seriesEntity.getId());
        seriesEntity.setCurrentCorrelative(seriesEntity.getCurrentCorrelative() + 1);
        documentSeriesRepository.save(seriesEntity);
        return String.format("%s-%05d", series, seriesEntity.getCurrentCorrelative());
    }
}
