package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderWarehouseUnitEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.OnlineSaleItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.OnlineSaleRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderWarehouseUnitRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class CustomerShipmentDispatchService {

    private final ProductionOrderRepository productionOrderRepository;
    private final ProductionOrderItemRepository productionOrderItemRepository;
    private final ProductionOrderWarehouseUnitRepository warehouseUnitRepository;
    private final OnlineSaleRepository onlineSaleRepository;
    private final OnlineSaleItemRepository onlineSaleItemRepository;
    private final OnlineSaleShipmentNumberService onlineSaleShipmentNumberService;
    private final ProductionOrderWarehouseUnitService productionOrderWarehouseUnitService;
    private final ProductInventoryService productInventoryService;
    private final SecurityUtil securityUtil;

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> dispatchDirectOnlineSale(long onlineSaleId, Map<String, String> body)
            throws ResourceNotFoundException, BusinessException {
        OnlineSaleEntity sale = onlineSaleRepository.findById(onlineSaleId)
                .orElseThrow(() -> new ResourceNotFoundException("Online Sale", onlineSaleId));

        if (Boolean.TRUE.equals(sale.getInProductionOrder())) {
            throw new BusinessException("Esta venta está vinculada a una orden de producción. Despáchala desde su OP.");
        }
        if ("ENVIADO".equals(sale.getStatus()) || "ENTREGADO".equals(sale.getStatus())) {
            throw new BusinessException("Esta venta ya fue despachada. Estado actual: " + sale.getStatus());
        }
        if (!"PRODUCIDO".equals(sale.getStatus())) {
            throw new BusinessException("Solo se pueden despachar ventas directas en estado PRODUCIDO. Estado actual: " + sale.getStatus());
        }

        // Inventario ya salió en prepare (ONLINE_SALE_PREPARE); aquí solo cambia estado. Si un «Anular envío»
        // regresó esa salida a Devoluciones, la pieza vuelve a salir de ahí.
        redeductPrepareReversedToReturns(sale);
        onlineSaleShipmentNumberService.assignIfMissing(sale);
        String shipmentNumber = sale.getShipmentNumber();
        String guideWarning = markDispatched(sale, body);
        onlineSaleRepository.save(sale);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("message", "Envío " + shipmentNumber + " despachado para " + sale.getCustomerName());
        result.put("shipmentNumber", shipmentNumber);
        result.put("saleStatus", sale.getStatus());
        result.put("allDispatched", true);
        putGuideWarning(result, guideWarning);
        return result;
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> dispatchCustomerShipment(
            long productionOrderId,
            long onlineSaleId,
            Map<String, String> body)
            throws ResourceNotFoundException, BusinessException {

        ProductionOrderEntity po = productionOrderRepository.findById(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", productionOrderId));

        if (!"VENTA_EN_LINEA".equals(po.getOrderType())) {
            throw new BusinessException("Solo se pueden despachar envíos a cliente en órdenes de tipo VENTA_EN_LINEA");
        }

        List<Long> linkedSaleIds = productionOrderItemRepository
                .findDistinctOnlineSaleIdsByProductionOrderId(productionOrderId);
        if (!linkedSaleIds.contains(onlineSaleId)) {
            throw new BusinessException("La venta no pertenece a esta orden de producción");
        }

        OnlineSaleEntity sale = onlineSaleRepository.findById(onlineSaleId)
                .orElseThrow(() -> new ResourceNotFoundException("Online Sale", onlineSaleId));

        if ("ENVIADO".equals(sale.getStatus()) || "ENTREGADO".equals(sale.getStatus())) {
            throw new BusinessException("Esta venta ya fue despachada. Estado actual: " + sale.getStatus());
        }

        // No se envía lo que producción no ha terminado (caso OPL-1772: se marcó enviada con la tarea pendiente).
        productionOrderWarehouseUnitService.assertSaleLinesProduced(productionOrderId, onlineSaleId, "enviar");

        // Sin validar recepción PT completa: el despacho operativo no debe bloquearse por piezas pendientes.
        onlineSaleShipmentNumberService.assignIfMissing(sale);
        String shipmentNumber = sale.getShipmentNumber();

        deductInventoryForReceivedUnits(productionOrderId, sale);

        String guideWarning = markDispatched(sale, body);
        onlineSaleRepository.save(sale);

        productionOrderWarehouseUnitService.markUnitsShippedForOnlineSale(
                productionOrderId,
                onlineSaleId,
                securityUtil.getCurrentUserId());

        List<Long> saleIds = productionOrderItemRepository.findDistinctOnlineSaleIdsByProductionOrderId(productionOrderId);
        boolean allDispatched = saleIds.stream().allMatch(sId -> {
            OnlineSaleEntity s = onlineSaleRepository.findById(sId).orElse(null);
            return s != null && ("ENVIADO".equals(s.getStatus()) || "ENTREGADO".equals(s.getStatus()));
        });

        if (allDispatched && !"COMPLETED".equals(po.getStatus())) {
            po.setStatus("COMPLETED");
            productionOrderRepository.save(po);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("message", "Envío " + shipmentNumber + " despachado para " + sale.getCustomerName());
        result.put("shipmentNumber", shipmentNumber);
        result.put("saleStatus", sale.getStatus());
        result.put("allDispatched", allDispatched);
        putGuideWarning(result, guideWarning);
        return result;
    }

    /** Transportistas que generan guía; sin ella la conciliación no puede ligar lo que liquidan con la venta. */
    static final Set<String> CARRIERS_WITH_GUIDE = Set.of("FORZA_DELIVERY", "GUATEX");

    /**
     * Pasa la venta a ENVIADO, guarda guía y transportista si vienen y registra el momento del despacho.
     * La guía es solo un aviso: el despacho físico nunca se bloquea por ella.
     *
     * @return mensaje de aviso si falta la guía de un transportista que la genera; null si no hay nada que avisar
     */
    String markDispatched(OnlineSaleEntity sale, Map<String, String> body) {
        sale.setStatus("ENVIADO");
        sale.setDispatchedAt(GuatemalaDateTime.now());
        if (body != null && body.get("guideNumber") != null) {
            sale.setGuideNumber(body.get("guideNumber"));
        }
        if (body != null && body.get("shippingCarrier") != null) {
            sale.setShippingCarrier(body.get("shippingCarrier"));
        }
        boolean needsGuide = sale.getShippingCarrier() != null
                && CARRIERS_WITH_GUIDE.contains(sale.getShippingCarrier().trim().toUpperCase());
        boolean hasGuide = sale.getGuideNumber() != null && !sale.getGuideNumber().isBlank();
        if (needsGuide && !hasGuide) {
            return "El envío salió sin número de guía. Regístrela en Ventas Online: sin guía no se puede conciliar el cobro con "
                    + sale.getShippingCarrier().trim() + ".";
        }
        return null;
    }

    private static void putGuideWarning(Map<String, Object> result, String guideWarning) {
        if (guideWarning != null) {
            result.put("warning", guideWarning);
        }
    }

    /**
     * Baja PT/Devoluciones por cada pieza RECEIVED aún no despachada (idempotente por unit id).
     * Si la venta ya salió en prepare ({@code ONLINE_SALE_PREPARE}), no vuelve a descontar.
     */
    private void deductInventoryForReceivedUnits(long productionOrderId, OnlineSaleEntity sale)
            throws BusinessException {
        // Líneas de la venta que se resolvieron como DESPACHO desde inventario (venta mixta) y nadie preparó:
        // no pertenecen a la OP, así que sin esto el envío salía y la pieza se quedaba en Bodega PT/Devoluciones.
        deductUnpreparedDispatchLines(sale);

        // «Preparar envío» pudo sacar ya la venta del inventario; en una venta mixta solo sacó la línea de
        // inventario y la pieza producida sigue en bodega: se descuenta aquí.
        Map<Long, BigDecimal> coveredByPrepare = productInventoryService.producedUnitsCoveredByPrepare(
                sale.getId(), dispatchRouteQtyByProduct(sale));

        List<ProductionOrderItemEntity> items = productionOrderItemRepository
                .findByProductionOrderId(productionOrderId).stream()
                .filter(i -> Objects.equals(i.getOnlineSaleId(), sale.getId()))
                .collect(Collectors.toList());
        if (items.isEmpty()) {
            return;
        }

        Map<Long, ProductionOrderItemEntity> itemsById = items.stream()
                .collect(Collectors.toMap(ProductionOrderItemEntity::getId, i -> i, (a, b) -> a));
        List<Long> itemIds = items.stream().map(ProductionOrderItemEntity::getId).collect(Collectors.toList());
        List<ProductionOrderWarehouseUnitEntity> units = warehouseUnitRepository
                .findByProductionOrderIdAndProductionOrderItemIdIn(productionOrderId, itemIds);

        String referenceNumber = sale.getShipmentNumber() != null && !sale.getShipmentNumber().isBlank()
                ? sale.getShipmentNumber()
                : sale.getSaleNumber();
        String description = "Despacho venta en línea " + (referenceNumber != null ? referenceNumber : "#" + sale.getId())
                + customerSuffix(sale)
                + " · salida de la pieza producida para esta venta (OP) al despachar el envío";
        // La pieza se produjo para esta venta y entró a Bodega PT: sale de PT. Si antes se anuló su envío, la
        // pieza quedó en Devoluciones y sale de ahí.
        ProductInventoryService.DispatchSource source = productInventoryService.hasAnyMovementForReference(
                ProductInventoryService.REF_ONLINE_SALE_WH_RETURN, sale.getId())
                ? ProductInventoryService.DispatchSource.RETURNS_FIRST
                : ProductInventoryService.DispatchSource.PT_FIRST;

        for (ProductionOrderWarehouseUnitEntity unit : units) {
            if (!ProductionOrderWarehouseUnitService.STATUS_RECEIVED.equals(
                    normalizeReceiptStatus(unit.getReceiptStatus()))) {
                continue;
            }
            if (unit.getShippedAt() != null) {
                continue;
            }
            ProductionOrderItemEntity item = itemsById.get(unit.getProductionOrderItemId());
            if (item == null || item.getProductId() == null) {
                continue;
            }
            BigDecimal covered = coveredByPrepare.getOrDefault(item.getProductId(), BigDecimal.ZERO);
            if (covered.compareTo(BigDecimal.ONE) >= 0) {
                coveredByPrepare.put(item.getProductId(), covered.subtract(BigDecimal.ONE));
                continue;
            }
            String sizeLabel = unit.getSizeKey() == null || unit.getSizeKey().isBlank()
                    ? null
                    : unit.getSizeKey();
            Long colorId = item.getColorId() != null ? item.getColorId() : unit.getColorId();

            productInventoryService.decrementFromDispatchWarehouses(
                    item.getProductId(),
                    colorId,
                    sizeLabel,
                    BigDecimal.ONE,
                    ProductInventoryService.MOVEMENT_ONLINE_SALE_DISPATCH,
                    sale.getId(),
                    referenceNumber,
                    description,
                    ProductInventoryService.MOVEMENT_ONLINE_SALE_DISPATCH,
                    unit.getId(),
                    source);
        }
    }

    /**
     * Descuenta las líneas con ruta DISPATCH que todavía no tienen salida de inventario. Usa el mismo
     * movimiento y el mismo id de línea que «Preparar envío» ({@code ONLINE_SALE_PREPARE}), así que si ya
     * se prepararon no vuelve a descontar. Sale de la bodega elegida al revisar la venta o, si no se eligió,
     * de Devoluciones primero. El despacho no se bloquea si falta stock.
     */
    private void deductUnpreparedDispatchLines(OnlineSaleEntity sale) throws BusinessException {
        String ref = sale.getShipmentNumber() != null && !sale.getShipmentNumber().isBlank()
                ? sale.getShipmentNumber()
                : sale.getSaleNumber();
        for (OnlineSaleItemEntity item : onlineSaleItemRepository.findByOnlineSaleIdOrderByIdAsc(sale.getId())) {
            if (item.getProductId() == null || item.getFulfillmentRoute() == null
                    || !"DISPATCH".equalsIgnoreCase(item.getFulfillmentRoute().trim())) {
                continue;
            }
            int qty = item.getQuantity() != null ? item.getQuantity() : 1;
            if (qty <= 0) {
                continue;
            }
            String description = "Despacho venta en línea " + (ref != null ? ref : "#" + sale.getId())
                    + customerSuffix(sale)
                    + " · línea marcada «despachar desde inventario» que no se había preparado; "
                    + "se descuenta al despachar el envío" + OnlineSaleService.stockLineSourceNote(item);
            productInventoryService.decrementFromDispatchWarehouses(
                    item.getProductId(),
                    item.getColorId(),
                    item.getSize(),
                    BigDecimal.valueOf(qty),
                    ProductInventoryService.REF_ONLINE_SALE_PREPARE,
                    sale.getId(),
                    sale.getSaleNumber(),
                    description,
                    ProductInventoryService.REF_ONLINE_SALE_PREPARE,
                    item.getId(),
                    false,
                    OnlineSaleService.stockLineSource(item));
        }
    }

    /** Cantidad que la venta pidió despachar desde inventario (ruta DISPATCH), por producto. */
    private Map<Long, BigDecimal> dispatchRouteQtyByProduct(OnlineSaleEntity sale) {
        Map<Long, BigDecimal> byProduct = new java.util.HashMap<>();
        for (OnlineSaleItemEntity item : onlineSaleItemRepository.findByOnlineSaleIdOrderByIdAsc(sale.getId())) {
            if (item.getProductId() == null || item.getFulfillmentRoute() == null
                    || !"DISPATCH".equalsIgnoreCase(item.getFulfillmentRoute().trim())) {
                continue;
            }
            int qty = item.getQuantity() != null ? item.getQuantity() : 1;
            if (qty > 0) {
                byProduct.merge(item.getProductId(), BigDecimal.valueOf(qty), BigDecimal::add);
            }
        }
        return byProduct;
    }

    private static String customerSuffix(OnlineSaleEntity sale) {
        String name = sale.getCustomerName();
        return name == null || name.isBlank() ? "" : " · cliente " + name.trim();
    }

    /**
     * Venta directa preparada desde inventario cuyo envío se anuló: la anulación devolvió la salida
     * {@code ONLINE_SALE_PREPARE} a Devoluciones, así que al despacharla de nuevo hay que descontarla otra
     * vez (Devoluciones primero). Sin esto la pieza salía físicamente y seguía en Devoluciones.
     */
    private void redeductPrepareReversedToReturns(OnlineSaleEntity sale) throws BusinessException {
        if (!productInventoryService.hasAnyMovementForReference(ProductInventoryService.REF_ONLINE_SALE_PREPARE, sale.getId())
                || productInventoryService.hasNetOutboundForReference(ProductInventoryService.REF_ONLINE_SALE_PREPARE, sale.getId())) {
            return;
        }
        String description = "Despacho venta online #" + (sale.getSaleNumber() != null ? sale.getSaleNumber() : sale.getId())
                + " tras anular envío";
        for (OnlineSaleItemEntity item : onlineSaleItemRepository.findByOnlineSaleIdOrderByIdAsc(sale.getId())) {
            if (item.getProductId() == null) {
                continue;
            }
            int qty = item.getQuantity() != null ? item.getQuantity() : 1;
            if (qty <= 0) {
                continue;
            }
            productInventoryService.decrementFromDispatchWarehouses(
                    item.getProductId(),
                    item.getColorId(),
                    item.getSize(),
                    BigDecimal.valueOf(qty),
                    ProductInventoryService.REF_ONLINE_SALE_PREPARE,
                    sale.getId(),
                    sale.getSaleNumber(),
                    description,
                    ProductInventoryService.REF_ONLINE_SALE_PREPARE,
                    item.getId(),
                    false,
                    ProductInventoryService.DispatchSource.RETURNS_FIRST);
        }
    }

    private static String normalizeReceiptStatus(String status) {
        return status == null ? "" : status.trim().toUpperCase();
    }
}
