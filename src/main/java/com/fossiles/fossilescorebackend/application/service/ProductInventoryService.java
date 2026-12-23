package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.request.ProductInventoryLocationRequest;
import com.fossiles.fossilescorebackend.application.dto.request.ProductInventoryUpdateRequest;
import com.fossiles.fossilescorebackend.application.dto.response.CriticalProductInventoryResponse;
import com.fossiles.fossilescorebackend.application.dto.response.ProductInventoryKardexResponse;
import com.fossiles.fossilescorebackend.application.dto.response.ProductInventoryLocationResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.*;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.*;
import com.fossiles.fossilescorebackend.infrastructure.util.CinchoProductUtils;
import com.fossiles.fossilescorebackend.infrastructure.util.ProductInventorySizesJson;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(rollbackFor = Exception.class)
public class ProductInventoryService {

    public static final String MOVEMENT_SHIPMENT = "SHIPMENT";
    /** Salida de PT/Devoluciones al despachar una venta OPL a cliente. */
    public static final String MOVEMENT_ONLINE_SALE_DISPATCH = "ONLINE_SALE_DISPATCH";
    public static final String REF_ONLINE_SALE_PREPARE = "ONLINE_SALE_PREPARE";
    private static final String REVERSAL_SUFFIX = "_REVERSAL";
    /** Salidas de reenvío escritas por versiones anteriores; se netean junto a las de tipo SHIPMENT. */
    private static final String LEGACY_MOVEMENT_SHIPMENT_REDISPATCH = "SHIPMENT_REDISPATCH";

    private final ProductInventoryLocationRepository productInventoryLocationRepository;
    private final ProductInventoryKardexRepository productInventoryKardexRepository;
    private final ProductRepository productRepository;
    private final LocationRepository locationRepository;
    private final InventoryLocationTypeRepository inventoryLocationTypeRepository;
    private final ProductFifoBatchRepository productFifoBatchRepository;
    private final ColorRepository colorRepository;
    private final ProductCategoryRepository productCategoryRepository;
    private final com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil securityUtil;
    private final OnlineSaleReturnsWarehouseLocator returnsWarehouseLocator;
    private final KioskInventoryGuard kioskInventoryGuard;

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    // ========== PRODUCT INVENTORY LOCATION ==========

    /**
     * Cantidad disponible en una ubicación para una línea de producto (FOSS con sizes_data por talla).
     */
    @Transactional(readOnly = true)
    public BigDecimal getAvailableQuantity(Long productId, Long locationId, Long colorId, String sizeLabel) {
        Optional<ProductInventoryLocation> opt =
                productInventoryLocationRepository.findByProductIdAndLocationIdAndColorId(productId, locationId, colorId);
        if (opt.isEmpty()) {
            return BigDecimal.ZERO;
        }
        ProductInventoryLocation pil = opt.get();
        ProductEntity p = productRepository.findById(productId).orElse(null);
        if (!CinchoProductUtils.isFossCinchoProduct(p)) {
            return pil.getQuantity() != null ? pil.getQuantity() : BigDecimal.ZERO;
        }
        Map<String, BigDecimal> bySize = ProductInventorySizesJson.parse(pil.getSizesData());
        if (bySize.isEmpty()) {
            return pil.getQuantity() != null ? pil.getQuantity() : BigDecimal.ZERO;
        }
        String sk = ProductInventorySizesJson.normalizeKey(sizeLabel);
        if (sk.isEmpty()) {
            return BigDecimal.ZERO;
        }
        BigDecimal q = bySize.get(sk);
        return q != null ? q : BigDecimal.ZERO;
    }

    /** True si el producto lleva su stock desglosado por talla (cinchos): sin talla no se encuentra stock. */
    @Transactional(readOnly = true)
    public boolean tracksStockBySize(Long productId) {
        if (productId == null) {
            return false;
        }
        return CinchoProductUtils.isFossCinchoProduct(productRepository.findById(productId).orElse(null));
    }

    /**
     * De qué bodega se descuenta primero una salida. Las piezas hechas a pedido (OPL, OPCK, OPI, OPC)
     * entran a Bodega PT al recibirse, así que su salida debe salir de PT; si se descontara
     * Devoluciones, PT quedaría con la pieza de más y Devoluciones con una de menos. El stock libre y
     * las ventas en línea tomadas de inventario consumen Devoluciones primero.
     */
    public enum DispatchSource {
        RETURNS_FIRST,
        PT_FIRST,
        /** Solo Devoluciones: las OPI (envíos internos a colaboradores) no consumen Bodega PT. */
        RETURNS_ONLY,
        /** Solo Bodega PT: envíos de una distribución; Devoluciones únicamente con autorización explícita. */
        PT_ONLY
    }

    /**
     * Bodegas de despacho PT: Devoluciones primero, luego Bodega PT (misma regla que venta en línea).
     */
    @Transactional(readOnly = true)
    public List<LocationEntity> getDispatchSourceWarehouses() throws BusinessException {
        return getDispatchSourceWarehouses(DispatchSource.RETURNS_FIRST);
    }

    @Transactional(readOnly = true)
    public List<LocationEntity> getDispatchSourceWarehouses(DispatchSource source) throws BusinessException {
        List<LocationEntity> warehouses = new ArrayList<>();
        if (source == DispatchSource.PT_ONLY) {
            LocationEntity bodegaPt = findBodegaPtLocation();
            if (bodegaPt == null) {
                throw new BusinessException("No existe una ubicacion configurada para BODEGA_PT.");
            }
            warehouses.add(bodegaPt);
            return warehouses;
        }
        returnsWarehouseLocator.find().ifPresent(warehouses::add);
        if (source == DispatchSource.RETURNS_ONLY) {
            if (warehouses.isEmpty()) {
                throw new BusinessException("No existe una ubicacion configurada para Devoluciones.");
            }
            return warehouses;
        }
        LocationEntity bodegaPt = findBodegaPtLocation();
        if (bodegaPt == null) {
            throw new BusinessException("No existe una ubicacion configurada para BODEGA_PT.");
        }
        boolean ptAlreadyListed = warehouses.stream()
                .anyMatch(loc -> Objects.equals(loc.getId(), bodegaPt.getId()));
        if (!ptAlreadyListed) {
            warehouses.add(bodegaPt);
        }
        if (source == DispatchSource.PT_FIRST) {
            // Bodega PT al frente; Devoluciones queda como respaldo si PT no alcanza.
            warehouses.sort(Comparator.comparing((LocationEntity loc) -> !Objects.equals(loc.getId(), bodegaPt.getId())));
        }
        return warehouses;
    }

    @Transactional(readOnly = true)
    public BigDecimal getAvailableQuantityAcrossDispatchWarehouses(
            Long productId, Long colorId, String sizeLabel) throws BusinessException {
        return getAvailableQuantityAcrossDispatchWarehouses(productId, colorId, sizeLabel, DispatchSource.RETURNS_FIRST);
    }

    @Transactional(readOnly = true)
    public BigDecimal getAvailableQuantityAcrossDispatchWarehouses(
            Long productId, Long colorId, String sizeLabel, DispatchSource source) throws BusinessException {
        BigDecimal total = BigDecimal.ZERO;
        for (LocationEntity loc : getDispatchSourceWarehouses(source)) {
            total = total.add(getAvailableQuantity(productId, loc.getId(), colorId, sizeLabel));
        }
        return total;
    }

    /**
     * Tipos de movimiento que participan del neto de una salida: la salida original, su reversión y
     * las variantes históricas de reenvío. Las salidas son negativas y las reversiones positivas,
     * de modo que el neto es lo que sigue realmente descargado del inventario.
     */
    private List<String> movementFamily(String movementType) {
        List<String> family = new ArrayList<>();
        family.add(movementType);
        family.add(reversalMovementType(movementType));
        if (MOVEMENT_SHIPMENT.equals(movementType)) {
            family.add(LEGACY_MOVEMENT_SHIPMENT_REDISPATCH);
            family.add(reversalMovementType(LEGACY_MOVEMENT_SHIPMENT_REDISPATCH));
        }
        return family;
    }

    public static String reversalMovementType(String movementType) {
        return movementType + REVERSAL_SUFFIX;
    }

    /**
     * Cantidad de una línea de documento que sigue descargada del inventario, ya descontadas las
     * reversiones. {@code locationId} null netea sobre todas las ubicaciones.
     */
    @Transactional(readOnly = true)
    public BigDecimal getNetConsumedForLine(
            String referenceType,
            Long referenceId,
            String movementType,
            Long productId,
            Long locationId,
            Long colorId,
            Long referenceLineId) {
        if (referenceType == null || referenceId == null || movementType == null || productId == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal signedSum = productInventoryKardexRepository.sumSignedQuantityForLine(
                referenceType, referenceId, movementFamily(movementType), productId,
                locationId, colorId, referenceLineId);
        if (signedSum == null) {
            return BigDecimal.ZERO;
        }
        // Las salidas se guardan en negativo: el neto consumido es su opuesto.
        return signedSum.negate().max(BigDecimal.ZERO);
    }

    /**
     * @deprecated usar {@link #getNetConsumedForLine} indicando la línea del documento; sin línea no
     *             se distinguen dos tallas del mismo producto+color dentro del mismo documento.
     */
    @Deprecated
    @Transactional(readOnly = true)
    public BigDecimal getConsumedQuantityForReference(
            String referenceType,
            Long referenceId,
            String movementType,
            Long productId,
            Long colorId) {
        if (referenceType == null || referenceId == null || movementType == null || productId == null) {
            return BigDecimal.ZERO;
        }
        List<String> family = movementFamily(movementType);
        BigDecimal signedSum = productInventoryKardexRepository
                .findByReferenceTypeAndReferenceId(referenceType, referenceId).stream()
                .filter(k -> family.contains(k.getMovementType()))
                .filter(k -> productId.equals(k.getProductId()))
                .filter(k -> Objects.equals(colorId, k.getColorId()))
                .map(k -> k.getQuantity() != null ? k.getQuantity() : BigDecimal.ZERO)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return signedSum.negate().max(BigDecimal.ZERO);
    }

    public void decrementFromDispatchWarehouses(
            Long productId,
            Long colorId,
            String sizeLabel,
            BigDecimal quantity,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description,
            String kardexMovementType) throws BusinessException {
        decrementFromDispatchWarehouses(productId, colorId, sizeLabel, quantity, referenceType,
                referenceId, referenceNumber, description, kardexMovementType, null, true);
    }

    /**
     * Descuenta inventario para envío/distribución: consume primero Devoluciones y luego Bodega PT.
     * <p>
     * {@code referenceLineId} identifica la línea del documento y es lo que hace idempotente la
     * operación sin colisionar entre tallas del mismo producto+color. Omitirlo mantiene el
     * comportamiento antiguo (una sola línea por producto+color) y no debería usarse en código nuevo.
     */
    public void decrementFromDispatchWarehouses(
            Long productId,
            Long colorId,
            String sizeLabel,
            BigDecimal quantity,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description,
            String kardexMovementType,
            Long referenceLineId) throws BusinessException {
        decrementFromDispatchWarehouses(productId, colorId, sizeLabel, quantity, referenceType,
                referenceId, referenceNumber, description, kardexMovementType, referenceLineId, true,
                DispatchSource.RETURNS_FIRST);
    }

    /** Igual que la anterior, indicando de qué bodega se descuenta primero. */
    public void decrementFromDispatchWarehouses(
            Long productId,
            Long colorId,
            String sizeLabel,
            BigDecimal quantity,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description,
            String kardexMovementType,
            Long referenceLineId,
            DispatchSource source) throws BusinessException {
        decrementFromDispatchWarehouses(productId, colorId, sizeLabel, quantity, referenceType,
                referenceId, referenceNumber, description, kardexMovementType, referenceLineId, true, source);
    }

    public void decrementFromDispatchWarehouses(
            Long productId,
            Long colorId,
            String sizeLabel,
            BigDecimal quantity,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description,
            String kardexMovementType,
            Long referenceLineId,
            boolean requireSufficientStock) throws BusinessException {
        decrementFromDispatchWarehouses(productId, colorId, sizeLabel, quantity, referenceType,
                referenceId, referenceNumber, description, kardexMovementType, referenceLineId,
                requireSufficientStock, DispatchSource.RETURNS_FIRST);
    }

    public void decrementFromDispatchWarehouses(
            Long productId,
            Long colorId,
            String sizeLabel,
            BigDecimal quantity,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description,
            String kardexMovementType,
            Long referenceLineId,
            boolean requireSufficientStock,
            DispatchSource source) throws BusinessException {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        String movementType = (kardexMovementType != null && !kardexMovementType.isBlank())
                ? kardexMovementType
                : referenceType;

        assertSizeProvidedWhenRequired(productId, sizeLabel);
        Long effectiveColorId = resolveDispatchColorId(productId, colorId);

        BigDecimal alreadyConsumed = getNetConsumedForLine(
                referenceType, referenceId, movementType, productId, null, effectiveColorId, referenceLineId);
        BigDecimal remaining = quantity.subtract(alreadyConsumed);
        if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }

        for (LocationEntity loc : getDispatchSourceWarehouses(source)) {
            if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }
            BigDecimal available = getAvailableQuantity(productId, loc.getId(), effectiveColorId, sizeLabel);
            if (available.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            BigDecimal toConsume = available.min(remaining);
            BigDecimal consumed;
            try {
                consumed = applyDecrementToLocation(
                        productId,
                        loc.getId(),
                        effectiveColorId,
                        toConsume,
                        referenceType,
                        referenceId,
                        referenceNumber,
                        description,
                        sizeLabel,
                        movementType,
                        referenceLineId);
            } catch (ResourceNotFoundException e) {
                throw new BusinessException("Sin inventario registrado para producto en ubicacion " + loc.getName());
            }
            // Solo se descuenta lo realmente aplicado: si el movimiento ya existía, consumed es cero
            // y la línea sigue buscando en la siguiente bodega en lugar de darse por cumplida.
            remaining = remaining.subtract(consumed);
        }

        if (remaining.compareTo(BigDecimal.ZERO) > 0 && requireSufficientStock) {
            throw new BusinessException(
                    "Stock insuficiente en Devoluciones / Bodega PT (faltan " + remaining + " unidades).");
        }
    }

    /** Lo que un documento sacó de una bodega y sigue fuera (salida neta positiva). */
    public record NetOutflow(Long productId, Long colorId, String sizeLabel, Long locationId, String locationName,
                             BigDecimal quantity) {
    }

    /**
     * Salida neta del documento por producto, color, talla y bodega (lo ya devuelto se resta).
     * Solo lectura: sirve para avisar qué regresa antes de anular.
     */
    @Transactional(readOnly = true)
    public List<NetOutflow> netOutflowsByLocation(String referenceType, Long referenceId) {
        if (referenceType == null || referenceId == null) {
            return List.of();
        }
        Map<String, BigDecimal> net = new LinkedHashMap<>();
        Map<String, ProductInventoryKardex> sample = new LinkedHashMap<>();
        for (ProductInventoryKardex k : productInventoryKardexRepository
                .findByReferenceTypeAndReferenceId(referenceType, referenceId)) {
            if (k.getQuantity() == null) {
                continue;
            }
            String key = k.getProductId() + "|" + k.getColorId() + "|"
                    + (k.getSizeLabel() == null ? "" : k.getSizeLabel().trim()) + "|" + k.getLocationId();
            net.merge(key, k.getQuantity(), BigDecimal::add);
            sample.putIfAbsent(key, k);
        }
        List<NetOutflow> out = new ArrayList<>();
        Map<Long, String> names = new HashMap<>();
        for (Map.Entry<String, BigDecimal> e : net.entrySet()) {
            if (e.getValue().compareTo(BigDecimal.ZERO) >= 0) {
                continue;
            }
            ProductInventoryKardex k = sample.get(e.getKey());
            String locName = k.getLocationId() == null ? null
                    : names.computeIfAbsent(k.getLocationId(), id -> locationRepository.findById(id)
                            .map(LocationEntity::getName).orElse(null));
            out.add(new NetOutflow(k.getProductId(), k.getColorId(), k.getSizeLabel(), k.getLocationId(), locName,
                    e.getValue().negate()));
        }
        return out;
    }

    /** Salida neta de un documento por producto, sumando sus bodegas, colores y tallas. */
    @Transactional(readOnly = true)
    public Map<Long, BigDecimal> netOutflowByProduct(String referenceType, Long referenceId) {
        Map<Long, BigDecimal> byProduct = new HashMap<>();
        for (NetOutflow outflow : netOutflowsByLocation(referenceType, referenceId)) {
            byProduct.merge(outflow.productId(), outflow.quantity(), BigDecimal::add);
        }
        return byProduct;
    }

    /**
     * Piezas producidas de una venta en línea que «Preparar envío» ya sacó del inventario, por producto: lo
     * preparado menos lo que la venta pidió despachar desde inventario ({@code dispatchRouteQtyByProduct}).
     * En una venta mixta lo preparado es solo la línea de inventario, así que la pieza producida no queda
     * cubierta y debe descontarse al despachar.
     */
    @Transactional(readOnly = true)
    public Map<Long, BigDecimal> producedUnitsCoveredByPrepare(
            Long onlineSaleId, Map<Long, BigDecimal> dispatchRouteQtyByProduct) {
        Map<Long, BigDecimal> covered = new HashMap<>();
        for (Map.Entry<Long, BigDecimal> prepared : netOutflowByProduct(REF_ONLINE_SALE_PREPARE, onlineSaleId).entrySet()) {
            BigDecimal fromStock = dispatchRouteQtyByProduct == null ? BigDecimal.ZERO
                    : dispatchRouteQtyByProduct.getOrDefault(prepared.getKey(), BigDecimal.ZERO);
            BigDecimal surplus = prepared.getValue().subtract(fromStock);
            if (surplus.signum() > 0) {
                covered.put(prepared.getKey(), surplus);
            }
        }
        return covered;
    }

    /** Bodega PT (producto terminado). */
    public LocationEntity getBodegaPtLocation() throws BusinessException {
        return requireBodegaPtLocation();
    }

    /**
     * True si ya hubo salida neta para esa referencia (p. ej. venta preparada desde inventario).
     */
    public boolean hasNetOutboundForReference(String referenceType, Long referenceId) {
        if (referenceType == null || referenceId == null) {
            return false;
        }
        return productInventoryKardexRepository.findByReferenceTypeAndReferenceId(referenceType, referenceId).stream()
                .map(k -> k.getQuantity() != null ? k.getQuantity() : BigDecimal.ZERO)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .compareTo(BigDecimal.ZERO) < 0;
    }

    /**
     * True si el documento tiene alguna salida (cantidad negativa) en las bodegas de {@code source}
     * (p. ej. {@link DispatchSource#PT_ONLY} = Bodega PT). Sirve para saber si un envío ya tomó un
     * faltante autorizado de la otra cubeta antes de reescribir sus líneas.
     */
    @Transactional(readOnly = true)
    public boolean hasOutflowFromWarehouses(String referenceType, Long referenceId, DispatchSource source)
            throws BusinessException {
        if (referenceType == null || referenceId == null || source == null) {
            return false;
        }
        Set<Long> locationIds;
        try {
            locationIds = getDispatchSourceWarehouses(source).stream()
                    .map(LocationEntity::getId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());
        } catch (BusinessException ex) {
            // Si esa bodega no está configurada, nada pudo salir de ella.
            return false;
        }
        return productInventoryKardexRepository.findByReferenceTypeAndReferenceId(referenceType, referenceId).stream()
                .anyMatch(k -> k.getLocationId() != null
                        && locationIds.contains(k.getLocationId())
                        && k.getQuantity() != null
                        && k.getQuantity().compareTo(BigDecimal.ZERO) < 0);
    }

    /** True si el documento tiene cualquier movimiento de kardex (aunque su neto ya sea cero). */
    public boolean hasAnyMovementForReference(String referenceType, Long referenceId) {
        if (referenceType == null || referenceId == null) {
            return false;
        }
        return !productInventoryKardexRepository.findByReferenceTypeAndReferenceId(referenceType, referenceId).isEmpty();
    }

    /**
     * Devuelve al inventario las salidas de un documento y deja constancia en el kardex.
     * <p>
     * Es idempotente por neto: una línea ya revertida queda en cero y se ignora en llamadas
     * posteriores, de modo que editar dos veces un envío en tránsito no acredita el stock dos veces.
     *
     * @return unidades devueltas al inventario
     */
    public BigDecimal reverseDispatchOutflows(
            String referenceType,
            Long referenceId,
            String movementType,
            String referenceNumber,
            String description) throws BusinessException {
        if (referenceType == null || referenceId == null || movementType == null) {
            return BigDecimal.ZERO;
        }
        List<ProductInventoryKardex> rows = productInventoryKardexRepository
                .findByReferenceAndMovementTypes(referenceType, referenceId, movementFamily(movementType));

        // Una línea puede haber salido de varias bodegas: se revierte por (producto, ubicación,
        // color, talla, línea) para devolver cada unidad exactamente a donde salió.
        Map<String, ProductInventoryKardex> groups = new LinkedHashMap<>();
        for (ProductInventoryKardex row : rows) {
            groups.putIfAbsent(reversalGroupKey(row), row);
        }

        BigDecimal restoredTotal = BigDecimal.ZERO;
        for (ProductInventoryKardex sample : groups.values()) {
            BigDecimal net = getNetConsumedForLine(
                    referenceType,
                    referenceId,
                    movementType,
                    sample.getProductId(),
                    sample.getLocationId(),
                    sample.getColorId(),
                    sample.getReferenceLineId());
            if (net.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            try {
                BigDecimal before = readQuantity(sample.getProductId(), sample.getLocationId(), sample.getColorId());
                incrementInventory(
                        sample.getProductId(),
                        sample.getLocationId(),
                        sample.getColorId(),
                        net,
                        null,
                        referenceType,
                        referenceId,
                        referenceNumber,
                        description,
                        sample.getSizeLabel());
                BigDecimal after = readQuantity(sample.getProductId(), sample.getLocationId(), sample.getColorId());
                recordMovement(
                        sample.getProductId(),
                        sample.getLocationId(),
                        sample.getColorId(),
                        reversalMovementType(movementType),
                        net,
                        before,
                        after,
                        null,
                        referenceType,
                        referenceId,
                        referenceNumber,
                        description,
                        sample.getSizeLabel(),
                        sample.getReferenceLineId());
                restoredTotal = restoredTotal.add(net);
            } catch (ResourceNotFoundException e) {
                throw new BusinessException("No se pudo revertir inventario del documento: " + e.getMessage());
            }
        }
        return restoredTotal;
    }

    public static final String REF_ONLINE_SALE_WH_RETURN = "ONLINE_SALE_WH_RETURN";
    public static final String MOVEMENT_TRANSFER_OUT = "TRANSFER_OUT";
    public static final String MOVEMENT_TRANSFER_IN = "TRANSFER_IN";
    public static final String MOVEMENT_RETURN = "RETURN";

    /**
     * Revierte egresos de una venta online y deja el stock en una bodega destino (Devoluciones)
     * con movimientos visibles en ambas bodegas:
     * <ol>
     *   <li>Reversión en origen (anula el neto PREPARE/DISPATCH)</li>
     *   <li>Si el origen no es la bodega destino: TRANSFER_OUT en origen + RETURN/TRANSFER_IN en destino</li>
     * </ol>
     * Idempotente mientras el neto de la referencia siga negativo.
     */
    public BigDecimal reverseDispatchOutflowsToLocation(
            String referenceType,
            Long referenceId,
            String movementType,
            Long targetLocationId,
            String referenceNumber,
            String description) throws BusinessException {
        if (referenceType == null || referenceId == null || movementType == null || targetLocationId == null) {
            return BigDecimal.ZERO;
        }
        if (!hasNetOutboundForReference(referenceType, referenceId)) {
            return BigDecimal.ZERO;
        }
        List<ProductInventoryKardex> rows = productInventoryKardexRepository
                .findByReferenceAndMovementTypes(referenceType, referenceId, movementFamily(movementType));

        Map<String, ProductInventoryKardex> groups = new LinkedHashMap<>();
        for (ProductInventoryKardex row : rows) {
            if (row.getQuantity() == null || row.getQuantity().compareTo(BigDecimal.ZERO) >= 0) {
                continue;
            }
            groups.putIfAbsent(reversalGroupKey(row), row);
        }

        BigDecimal restoredTotal = BigDecimal.ZERO;
        for (ProductInventoryKardex sample : groups.values()) {
            Long sourceLocationId = sample.getLocationId();
            BigDecimal net = getNetConsumedForLine(
                    referenceType,
                    referenceId,
                    movementType,
                    sample.getProductId(),
                    sourceLocationId,
                    sample.getColorId(),
                    sample.getReferenceLineId());
            if (net.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            try {
                // 1) Devolver a origen: deja constancia de anulación y pone el neto del documento en 0
                BigDecimal beforeSrc = readQuantity(sample.getProductId(), sourceLocationId, sample.getColorId());
                incrementInventory(
                        sample.getProductId(),
                        sourceLocationId,
                        sample.getColorId(),
                        net,
                        null,
                        referenceType,
                        referenceId,
                        referenceNumber,
                        description,
                        sample.getSizeLabel());
                BigDecimal afterSrc = readQuantity(sample.getProductId(), sourceLocationId, sample.getColorId());
                recordMovement(
                        sample.getProductId(),
                        sourceLocationId,
                        sample.getColorId(),
                        reversalMovementType(movementType),
                        net,
                        beforeSrc,
                        afterSrc,
                        null,
                        referenceType,
                        referenceId,
                        referenceNumber,
                        description,
                        sample.getSizeLabel(),
                        sample.getReferenceLineId());

                if (!Objects.equals(sourceLocationId, targetLocationId)) {
                    // 2) Traslado origen → devoluciones (movimientos en ambas bodegas)
                    String xferDesc = description != null ? description : "Traslado a bodega de devoluciones";
                    decrementInventory(
                            sample.getProductId(),
                            sourceLocationId,
                            sample.getColorId(),
                            net,
                            REF_ONLINE_SALE_WH_RETURN,
                            referenceId,
                            referenceNumber,
                            xferDesc,
                            sample.getSizeLabel(),
                            MOVEMENT_TRANSFER_OUT,
                            sample.getReferenceLineId());

                    BigDecimal beforeTgt = readQuantity(sample.getProductId(), targetLocationId, sample.getColorId());
                    incrementInventory(
                            sample.getProductId(),
                            targetLocationId,
                            sample.getColorId(),
                            net,
                            null,
                            REF_ONLINE_SALE_WH_RETURN,
                            referenceId,
                            referenceNumber,
                            xferDesc,
                            sample.getSizeLabel());
                    BigDecimal afterTgt = readQuantity(sample.getProductId(), targetLocationId, sample.getColorId());
                    recordMovement(
                            sample.getProductId(),
                            targetLocationId,
                            sample.getColorId(),
                            MOVEMENT_RETURN,
                            net,
                            beforeTgt,
                            afterTgt,
                            null,
                            REF_ONLINE_SALE_WH_RETURN,
                            referenceId,
                            referenceNumber,
                            xferDesc,
                            sample.getSizeLabel(),
                            sample.getReferenceLineId());
                }
                restoredTotal = restoredTotal.add(net);
            } catch (ResourceNotFoundException e) {
                throw new BusinessException("No se pudo devolver inventario a la bodega destino: " + e.getMessage());
            }
        }
        return restoredTotal;
    }

    /**
     * Mueve cantidad desde Bodega PT hacia devoluciones con TRANSFER_OUT + RETURN (idempotente por referencia).
     * Útil cuando el despacho OPL no generó baja PREPARE/DISPATCH y el stock sigue en PT.
     */
    public BigDecimal transferFromBodegaPtToReturns(
            Long productId,
            Long colorId,
            String sizeLabel,
            BigDecimal quantity,
            Long returnsLocationId,
            Long referenceId,
            String referenceNumber,
            String description,
            Long referenceLineId) throws BusinessException {
        if (productId == null || returnsLocationId == null
                || quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        LocationEntity pt = requireBodegaPtLocation();
        if (Objects.equals(pt.getId(), returnsLocationId)) {
            return BigDecimal.ZERO;
        }

        BigDecimal already = getNetConsumedForLine(
                REF_ONLINE_SALE_WH_RETURN,
                referenceId,
                MOVEMENT_TRANSFER_OUT,
                productId,
                pt.getId(),
                colorId,
                referenceLineId);
        BigDecimal remaining = quantity.subtract(already);
        if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }

        BigDecimal available = getAvailableQuantity(productId, pt.getId(), colorId, sizeLabel);
        BigDecimal toMove = available.min(remaining);
        if (toMove.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }

        try {
            String desc = description != null ? description : "Anulación envío → bodega devoluciones";
            decrementInventory(
                    productId,
                    pt.getId(),
                    colorId,
                    toMove,
                    REF_ONLINE_SALE_WH_RETURN,
                    referenceId,
                    referenceNumber,
                    desc,
                    sizeLabel,
                    MOVEMENT_TRANSFER_OUT,
                    referenceLineId);

            BigDecimal beforeTgt = readQuantity(productId, returnsLocationId, colorId);
            incrementInventory(
                    productId,
                    returnsLocationId,
                    colorId,
                    toMove,
                    null,
                    REF_ONLINE_SALE_WH_RETURN,
                    referenceId,
                    referenceNumber,
                    desc,
                    sizeLabel);
            BigDecimal afterTgt = readQuantity(productId, returnsLocationId, colorId);
            recordMovement(
                    productId,
                    returnsLocationId,
                    colorId,
                    MOVEMENT_RETURN,
                    toMove,
                    beforeTgt,
                    afterTgt,
                    null,
                    REF_ONLINE_SALE_WH_RETURN,
                    referenceId,
                    referenceNumber,
                    desc,
                    sizeLabel,
                    referenceLineId);
            return toMove;
        } catch (ResourceNotFoundException e) {
            throw new BusinessException("No se pudo trasladar stock a devoluciones: " + e.getMessage());
        }
    }

    /**
     * Entrada a bodega de devoluciones con movimiento de kardex {@code RETURN} (idempotente por línea).
     */
    public void creditReturnsWithReturnMovement(
            Long productId,
            Long returnsLocationId,
            Long colorId,
            BigDecimal quantity,
            String sizeLabel,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description,
            Long referenceLineId) throws BusinessException {
        if (productId == null || returnsLocationId == null
                || quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        String refType = referenceType != null ? referenceType : REF_ONLINE_SALE_WH_RETURN;
        BigDecimal alreadyIn = productInventoryKardexRepository.sumSignedQuantityForLine(
                refType,
                referenceId,
                movementFamily(MOVEMENT_RETURN),
                productId,
                returnsLocationId,
                colorId,
                referenceLineId);
        if (alreadyIn != null && alreadyIn.compareTo(quantity) >= 0) {
            return;
        }
        BigDecimal toCredit = quantity.subtract(alreadyIn != null ? alreadyIn : BigDecimal.ZERO);
        if (toCredit.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        try {
            BigDecimal before = readQuantity(productId, returnsLocationId, colorId);
            incrementInventory(
                    productId,
                    returnsLocationId,
                    colorId,
                    toCredit,
                    null,
                    refType,
                    referenceId,
                    referenceNumber,
                    description,
                    sizeLabel);
            BigDecimal after = readQuantity(productId, returnsLocationId, colorId);
            recordMovement(
                    productId,
                    returnsLocationId,
                    colorId,
                    MOVEMENT_RETURN,
                    toCredit,
                    before,
                    after,
                    null,
                    refType,
                    referenceId,
                    referenceNumber,
                    description,
                    sizeLabel,
                    referenceLineId);
        } catch (ResourceNotFoundException e) {
            throw new BusinessException("No se pudo ingresar stock en devoluciones: " + e.getMessage());
        }
    }

    /**
     * Entrada a una bodega con su movimiento de kardex del tipo indicado. No es idempotente: quien llama
     * controla cuánto falta por ingresar (p. ej. el regreso de una salida especial).
     */
    public void creditWithMovement(
            Long productId,
            Long locationId,
            Long colorId,
            BigDecimal quantity,
            String sizeLabel,
            String movementType,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description) throws BusinessException {
        if (productId == null || locationId == null || quantity == null || quantity.signum() <= 0) {
            throw new BusinessException("La cantidad a ingresar debe ser mayor que cero.");
        }
        try {
            BigDecimal before = readQuantity(productId, locationId, colorId);
            incrementInventory(productId, locationId, colorId, quantity, null, referenceType, referenceId,
                    referenceNumber, description, sizeLabel);
            BigDecimal after = readQuantity(productId, locationId, colorId);
            recordMovement(productId, locationId, colorId, movementType, quantity, before, after, null,
                    referenceType, referenceId, referenceNumber, description, sizeLabel, null);
        } catch (ResourceNotFoundException e) {
            throw new BusinessException("No se pudo ingresar la existencia: " + e.getMessage());
        }
    }

    /**
     * Saca de bodega lo que un documento ingresó con {@link #creditReturnsWithReturnMovement} (se recibió por
     * error). Deja el neto del documento en cero, así que puede volver a recibirse. Devuelve lo revertido.
     */
    public BigDecimal reverseReturnEntries(String referenceType, Long referenceId, String description)
            throws BusinessException {
        if (referenceType == null || referenceId == null) {
            return BigDecimal.ZERO;
        }
        Map<String, ProductInventoryKardex> samples = new LinkedHashMap<>();
        Map<String, BigDecimal> nets = new LinkedHashMap<>();
        for (ProductInventoryKardex row : productInventoryKardexRepository.findByReferenceAndMovementTypes(
                referenceType, referenceId, movementFamily(MOVEMENT_RETURN))) {
            if (row.getQuantity() == null) {
                continue;
            }
            String key = reversalGroupKey(row);
            samples.putIfAbsent(key, row);
            nets.merge(key, row.getQuantity(), BigDecimal::add);
        }
        BigDecimal reversed = BigDecimal.ZERO;
        for (Map.Entry<String, ProductInventoryKardex> e : samples.entrySet()) {
            ProductInventoryKardex sample = e.getValue();
            BigDecimal net = nets.get(e.getKey());
            if (net.signum() <= 0) {
                continue;
            }
            try {
                BigDecimal before = readQuantity(sample.getProductId(), sample.getLocationId(), sample.getColorId());
                // Sin referencia: el kardex se escribe abajo. Con ella, el candado de salidas repetidas
                // impediría deshacer por segunda vez un documento que se volvió a recibir.
                decrementInventory(sample.getProductId(), sample.getLocationId(), sample.getColorId(), net,
                        null, null, null, null, sample.getSizeLabel(), null, null);
                BigDecimal after = readQuantity(sample.getProductId(), sample.getLocationId(), sample.getColorId());
                recordMovement(sample.getProductId(), sample.getLocationId(), sample.getColorId(),
                        reversalMovementType(MOVEMENT_RETURN), net.negate(), before, after, null,
                        referenceType, referenceId, sample.getReferenceNumber(), description,
                        sample.getSizeLabel(), sample.getReferenceLineId());
                reversed = reversed.add(net);
            } catch (ResourceNotFoundException ex) {
                throw new BusinessException("No se pudo sacar de inventario lo recibido: " + ex.getMessage());
            }
        }
        return reversed;
    }

    /** Pieza que está físicamente en bodega pero el sistema no la tenía, declarada al revisar una venta en línea. */
    public static final String REF_ONLINE_SALE_FOUND_STOCK = "ONLINE_SALE_FOUND_STOCK";
    public static final String MOVEMENT_ADJUSTMENT = "ADJUSTMENT";

    /**
     * Ajuste de entrada con movimiento de kardex, para que la salida que viene después quede respaldada.
     */
    public void registerFoundStock(
            Long productId,
            Long locationId,
            Long colorId,
            BigDecimal quantity,
            String sizeLabel,
            Long referenceId,
            String referenceNumber,
            String description,
            Long referenceLineId) throws BusinessException {
        if (productId == null || locationId == null
                || quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        assertSizeProvidedWhenRequired(productId, sizeLabel);
        // Fila de cincho sin desglose por talla: sumar con talla reemplazaría el total que ya tenía.
        boolean totalWithoutBreakdown = productInventoryLocationRepository
                .findByProductIdAndLocationIdAndColorId(productId, locationId, colorId)
                .map(pil -> pil.getQuantity() != null && pil.getQuantity().signum() > 0
                        && ProductInventorySizesJson.parse(pil.getSizesData()).isEmpty())
                .orElse(false);
        try {
            BigDecimal before = readQuantity(productId, locationId, colorId);
            incrementInventory(productId, locationId, colorId, quantity, null, REF_ONLINE_SALE_FOUND_STOCK,
                    referenceId, referenceNumber, description, totalWithoutBreakdown ? null : sizeLabel);
            BigDecimal after = readQuantity(productId, locationId, colorId);
            recordMovement(productId, locationId, colorId, MOVEMENT_ADJUSTMENT, quantity, before, after, null,
                    REF_ONLINE_SALE_FOUND_STOCK, referenceId, referenceNumber, description,
                    sizeLabel, referenceLineId);
        } catch (ResourceNotFoundException e) {
            throw new BusinessException("No se pudo registrar el ajuste de inventario: " + e.getMessage());
        }
    }

    // ========== EN TRÁNSITO ==========

    /** Ubicación donde quedan las unidades despachadas que el destino aún no ha recibido. */
    public static final String TRANSIT_LOCATION_CODE = "EN_TRANSITO";
    public static final String REF_SHIPMENT_TRANSIT = "SHIPMENT_TRANSIT";
    public static final String MOVEMENT_TRANSIT_IN = "TRANSIT_IN";
    public static final String MOVEMENT_TRANSIT_OUT = "TRANSIT_OUT";
    private static final List<String> TRANSIT_MOVEMENTS = List.of(MOVEMENT_TRANSIT_IN, MOVEMENT_TRANSIT_OUT);

    /**
     * Ubicación "En tránsito"; se crea la primera vez que se necesita para no depender de una
     * migración de datos.
     */
    public LocationEntity getOrCreateTransitLocation() {
        return locationRepository.findByCode(TRANSIT_LOCATION_CODE)
                .orElseGet(() -> locationRepository.save(LocationEntity.builder()
                        .code(TRANSIT_LOCATION_CODE)
                        .name("En tránsito")
                        .categoria("TRANSITO")
                        .build()));
    }

    /**
     * Reserva de Luis Felipe: las piezas de sus OPV/OPC ya están vendidas, así que desde que se reciben
     * en bodega hasta que se cierra la recepción viven aquí y no en Bodega PT ni en Devoluciones.
     */
    public static final String RESERVE_LOCATION_CODE = "RESERVA_LF";
    public static final String MOVEMENT_RESERVE_RELEASE = "RESERVE_RELEASE";

    public LocationEntity getOrCreateReserveLocation() {
        return locationRepository.findByCode(RESERVE_LOCATION_CODE)
                .orElseGet(() -> locationRepository.save(LocationEntity.builder()
                        .code(RESERVE_LOCATION_CODE)
                        .name("Reserva Luis Felipe (vendido)")
                        .categoria("RESERVA")
                        .build()));
    }

    public static final String MOVEMENT_RESERVE_TRANSFER_IN = "RESERVE_TRANSFER_IN";
    public static final String MOVEMENT_RESERVE_TRANSFER_OUT = "RESERVE_TRANSFER_OUT";
    /** Paso de una venta directa de Luis Felipe por su bodega: referencia el envío, no una pieza de orden. */
    public static final String REF_DIRECT_SALE_RESERVE = "DIRECT_SALE_RESERVE";

    /**
     * Venta directa de Luis Felipe (envío sin OP): lo que sale de Bodega PT/Devoluciones para el envío se
     * registra entrando a la bodega de Luis Felipe y saliendo de ella hacia el cliente, para que todo lo que
     * él vende pase por el kardex de su bodega. Entra y sale lo mismo, así que el saldo de la bodega no
     * cambia ni se toca la pieza de ninguna orden. Idempotente por línea: lo ya entregado no se repite.
     */
    public void passDirectSaleLineThroughReserve(
            Long shipmentId,
            String shipmentNumber,
            Long shipmentLineId,
            Long productId,
            Long colorId,
            String sizeLabel,
            BigDecimal quantity,
            String destination) throws BusinessException {
        if (shipmentId == null || productId == null || quantity == null || quantity.signum() <= 0) {
            return;
        }
        LocationEntity reserve = getOrCreateReserveLocation();
        BigDecimal delivered = getNetConsumedForLine(
                REF_DIRECT_SALE_RESERVE, shipmentId, MOVEMENT_RESERVE_RELEASE,
                productId, reserve.getId(), colorId, shipmentLineId);
        BigDecimal pending = quantity.subtract(delivered);
        if (pending.signum() <= 0) {
            return;
        }
        String document = shipmentNumber == null || shipmentNumber.isBlank() ? "envío directo" : shipmentNumber.trim();
        String customer = destination == null || destination.isBlank() ? "cliente" : destination.trim();
        String inDescription = "Entra a bodega Luis Felipe para el envío directo " + document;
        String outDescription = "Entrega al cliente en envío directo " + document + ": " + customer;
        try {
            BigDecimal before = readQuantity(productId, reserve.getId(), colorId);
            incrementInventory(productId, reserve.getId(), colorId, pending, null,
                    REF_DIRECT_SALE_RESERVE, shipmentId, shipmentNumber, inDescription, sizeLabel);
            BigDecimal after = readQuantity(productId, reserve.getId(), colorId);
            recordMovement(productId, reserve.getId(), colorId, MOVEMENT_RESERVE_TRANSFER_IN, pending,
                    before, after, null, REF_DIRECT_SALE_RESERVE, shipmentId, shipmentNumber, inDescription,
                    sizeLabel, shipmentLineId);
            decrementInventory(productId, reserve.getId(), colorId, pending,
                    REF_DIRECT_SALE_RESERVE, shipmentId, shipmentNumber, outDescription, sizeLabel,
                    MOVEMENT_RESERVE_RELEASE, shipmentLineId);
        } catch (ResourceNotFoundException e) {
            throw new BusinessException(
                    "No se pudo registrar el paso por la bodega de Luis Felipe: " + e.getMessage());
        }
    }

    /**
     * Deshace el paso por la bodega de Luis Felipe de una venta directa que se regresa o se anula: lo
     * entregado vuelve a su bodega y de ahí sale de regreso a la bodega de origen (que recibe su parte con la
     * reversión normal del envío). El saldo de la bodega de Luis Felipe queda igual.
     */
    public void reverseDirectSaleThroughReserve(Long shipmentId, String shipmentNumber) throws BusinessException {
        if (shipmentId == null) {
            return;
        }
        List<ProductInventoryKardex> rows = productInventoryKardexRepository.findByReferenceAndMovementTypes(
                REF_DIRECT_SALE_RESERVE, shipmentId, movementFamily(MOVEMENT_RESERVE_RELEASE));
        Map<String, ProductInventoryKardex> groups = new LinkedHashMap<>();
        for (ProductInventoryKardex row : rows) {
            groups.putIfAbsent(reversalGroupKey(row), row);
        }
        Map<String, BigDecimal> deliveredByGroup = new LinkedHashMap<>();
        for (Map.Entry<String, ProductInventoryKardex> group : groups.entrySet()) {
            ProductInventoryKardex sample = group.getValue();
            BigDecimal delivered = getNetConsumedForLine(
                    REF_DIRECT_SALE_RESERVE, shipmentId, MOVEMENT_RESERVE_RELEASE,
                    sample.getProductId(), sample.getLocationId(), sample.getColorId(), sample.getReferenceLineId());
            if (delivered.signum() > 0) {
                deliveredByGroup.put(group.getKey(), delivered);
            }
        }
        if (deliveredByGroup.isEmpty()) {
            return;
        }
        String document = shipmentNumber == null || shipmentNumber.isBlank() ? "envío directo" : shipmentNumber.trim();
        reverseDispatchOutflows(REF_DIRECT_SALE_RESERVE, shipmentId, MOVEMENT_RESERVE_RELEASE, shipmentNumber,
                "Regresa a bodega Luis Felipe: envío directo " + document + " revertido");
        String outDescription = "Sale de bodega Luis Felipe de regreso a su bodega de origen: envío directo "
                + document + " revertido";
        for (Map.Entry<String, BigDecimal> group : deliveredByGroup.entrySet()) {
            ProductInventoryKardex sample = groups.get(group.getKey());
            BigDecimal quantity = group.getValue();
            ProductInventoryLocation entity = findRowForUpdate(
                    sample.getProductId(), sample.getLocationId(), sample.getColorId())
                    .orElseThrow(() -> new BusinessException(
                            "No se encontró el stock en la bodega de Luis Felipe para revertir " + document));
            ProductEntity product = productRepository.findById(sample.getProductId()).orElse(null);
            BigDecimal before = entity.getQuantity() != null ? entity.getQuantity() : BigDecimal.ZERO;
            applyFossDecrementToEntity(entity, product, quantity, sample.getSizeLabel());
            BigDecimal after = entity.getQuantity() != null ? entity.getQuantity() : BigDecimal.ZERO;
            productInventoryLocationRepository.save(entity);
            try {
                recordMovement(sample.getProductId(), sample.getLocationId(), sample.getColorId(),
                        MOVEMENT_RESERVE_TRANSFER_OUT, quantity.negate(), before, after, null,
                        REF_DIRECT_SALE_RESERVE, shipmentId, shipmentNumber, outDescription,
                        sample.getSizeLabel(), sample.getReferenceLineId());
            } catch (ResourceNotFoundException e) {
                throw new BusinessException(
                        "No se pudo registrar la reversión en la bodega de Luis Felipe: " + e.getMessage());
            }
        }
    }

    /** Devoluciones dañadas o usadas: se guardan aparte para que no se despachen. */
    public static final String NON_SELLABLE_RETURNS_LOCATION_CODE = "DEV_NO_APTA";

    public LocationEntity getOrCreateNonSellableReturnsLocation() {
        return locationRepository.findByCode(NON_SELLABLE_RETURNS_LOCATION_CODE)
                .orElseGet(() -> locationRepository.save(LocationEntity.builder()
                        .code(NON_SELLABLE_RETURNS_LOCATION_CODE)
                        .name("Devoluciones no aptas")
                        .categoria("DEVOLUCION_NO_APTA")
                        .build()));
    }

    public static final String REF_KIOSK_DEPOSIT_RETURN = "KIOSK_DEPOSIT_RETURN";

    /**
     * Entrada a bodega de un producto que el kiosko devuelve a depósito. Revendible va a Devoluciones
     * (primera bodega de despacho); dañado a Devoluciones no aptas. Idempotente por movimiento de kiosko.
     */
    public void creditKioskDepositReturn(
            Long productId,
            Long colorId,
            String sizeLabel,
            BigDecimal quantity,
            boolean apto,
            Long kioskMovementId,
            String referenceNumber,
            String description) throws BusinessException {
        LocationEntity target;
        if (apto) {
            target = returnsWarehouseLocator.find().orElseThrow(() -> new BusinessException(
                    "No está configurada la bodega de devoluciones; no se puede recibir la devolución del kiosko."));
        } else {
            target = getOrCreateNonSellableReturnsLocation();
        }
        creditReturnsWithReturnMovement(productId, target.getId(), colorId, quantity, sizeLabel,
                REF_KIOSK_DEPOSIT_RETURN, kioskMovementId, referenceNumber, description, null);
    }

    /** Unidades de una línea de envío que siguen en tránsito (salieron de bodega y no se han recibido). */
    @Transactional(readOnly = true)
    public BigDecimal getTransitBalanceForLine(
            Long shipmentId, Long productId, Long colorId, Long referenceLineId) {
        Optional<LocationEntity> transit = locationRepository.findByCode(TRANSIT_LOCATION_CODE);
        if (transit.isEmpty() || shipmentId == null || productId == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal sum = productInventoryKardexRepository.sumSignedQuantityForLine(
                REF_SHIPMENT_TRANSIT, shipmentId, TRANSIT_MOVEMENTS, productId,
                transit.get().getId(), colorId, referenceLineId);
        return sum == null ? BigDecimal.ZERO : sum.max(BigDecimal.ZERO);
    }

    /**
     * Deja en tránsito la cantidad de la línea. Es idempotente: solo acredita lo que falta para que el
     * saldo en tránsito de la línea llegue a {@code quantity}.
     */
    public void creditTransitForLine(
            Long productId,
            Long colorId,
            String sizeLabel,
            BigDecimal quantity,
            Long shipmentId,
            String shipmentNumber,
            String description,
            Long referenceLineId) throws BusinessException {
        if (productId == null || shipmentId == null || quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        LocationEntity transit = getOrCreateTransitLocation();
        BigDecimal toCredit = quantity.subtract(
                getTransitBalanceForLine(shipmentId, productId, colorId, referenceLineId));
        if (toCredit.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        try {
            BigDecimal before = readQuantity(productId, transit.getId(), colorId);
            incrementInventory(productId, transit.getId(), colorId, toCredit, null,
                    REF_SHIPMENT_TRANSIT, shipmentId, shipmentNumber, description, sizeLabel);
            BigDecimal after = readQuantity(productId, transit.getId(), colorId);
            recordMovement(productId, transit.getId(), colorId, MOVEMENT_TRANSIT_IN, toCredit, before, after,
                    null, REF_SHIPMENT_TRANSIT, shipmentId, shipmentNumber, description, sizeLabel, referenceLineId);
        } catch (ResourceNotFoundException e) {
            throw new BusinessException("No se pudo registrar el envío en tránsito: " + e.getMessage());
        }
    }

    /**
     * Saca de tránsito hasta {@code quantity} unidades de la línea (recepción, regreso a bodega o
     * reversión del envío). Envíos despachados antes de existir la ubicación no tienen saldo y no
     * descuentan nada.
     *
     * @return unidades realmente descontadas de tránsito
     */
    public BigDecimal debitTransitForLine(
            Long productId,
            Long colorId,
            String sizeLabel,
            BigDecimal quantity,
            Long shipmentId,
            String shipmentNumber,
            String description,
            Long referenceLineId) throws BusinessException {
        if (productId == null || shipmentId == null || quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal toDebit = quantity.min(getTransitBalanceForLine(shipmentId, productId, colorId, referenceLineId));
        if (toDebit.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        LocationEntity transit = getOrCreateTransitLocation();
        ProductInventoryLocation row = findRowForUpdate(productId, transit.getId(), colorId)
                .orElseThrow(() -> new BusinessException(
                        "No hay fila de inventario en tránsito para el producto #" + productId));
        ProductEntity product = productRepository.findById(productId).orElse(null);
        BigDecimal before = row.getQuantity() != null ? row.getQuantity() : BigDecimal.ZERO;
        applyFossDecrementToEntity(row, product, toDebit, sizeLabel);
        productInventoryLocationRepository.save(row);
        BigDecimal after = row.getQuantity() != null ? row.getQuantity() : BigDecimal.ZERO;
        try {
            recordMovement(productId, transit.getId(), colorId, MOVEMENT_TRANSIT_OUT, toDebit.negate(), before, after,
                    null, REF_SHIPMENT_TRANSIT, shipmentId, shipmentNumber, description, sizeLabel, referenceLineId);
        } catch (ResourceNotFoundException e) {
            throw new BusinessException("No se pudo registrar la salida de tránsito: " + e.getMessage());
        }
        return toDebit;
    }

    /** Saca de tránsito todo el saldo pendiente de un envío (anulación, reversión o edición). */
    public BigDecimal clearTransitForShipment(Long shipmentId, String shipmentNumber, String description)
            throws BusinessException {
        if (shipmentId == null) {
            return BigDecimal.ZERO;
        }
        Map<String, ProductInventoryKardex> groups = new LinkedHashMap<>();
        for (ProductInventoryKardex row : productInventoryKardexRepository
                .findByReferenceAndMovementTypes(REF_SHIPMENT_TRANSIT, shipmentId, TRANSIT_MOVEMENTS)) {
            groups.putIfAbsent(reversalGroupKey(row), row);
        }
        BigDecimal cleared = BigDecimal.ZERO;
        for (ProductInventoryKardex sample : groups.values()) {
            BigDecimal balance = getTransitBalanceForLine(
                    shipmentId, sample.getProductId(), sample.getColorId(), sample.getReferenceLineId());
            cleared = cleared.add(debitTransitForLine(sample.getProductId(), sample.getColorId(),
                    sample.getSizeLabel(), balance, shipmentId, shipmentNumber, description,
                    sample.getReferenceLineId()));
        }
        return cleared;
    }

    /**
     * Regresa a Bodega PT unidades de un envío que no llegaron al destino: salen de tránsito y entran
     * a PT con movimiento {@code RETURN}.
     */
    public void returnTransitToBodegaPt(
            Long productId,
            Long colorId,
            String sizeLabel,
            BigDecimal quantity,
            Long shipmentId,
            String shipmentNumber,
            String description,
            Long referenceLineId) throws BusinessException {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        debitTransitForLine(productId, colorId, sizeLabel, quantity, shipmentId, shipmentNumber,
                description, referenceLineId);
        LocationEntity pt = requireBodegaPtLocation();
        try {
            BigDecimal before = readQuantity(productId, pt.getId(), colorId);
            incrementInventory(productId, pt.getId(), colorId, quantity, null,
                    REF_SHIPMENT_TRANSIT, shipmentId, shipmentNumber, description, sizeLabel);
            BigDecimal after = readQuantity(productId, pt.getId(), colorId);
            recordMovement(productId, pt.getId(), colorId, MOVEMENT_RETURN, quantity, before, after,
                    null, REF_SHIPMENT_TRANSIT, shipmentId, shipmentNumber, description, sizeLabel, referenceLineId);
        } catch (ResourceNotFoundException e) {
            throw new BusinessException("No se pudo regresar el producto a Bodega PT: " + e.getMessage());
        }
    }

    private LocationEntity requireBodegaPtLocation() throws BusinessException {
        LocationEntity pt = findBodegaPtLocation();
        if (pt == null) {
            throw new BusinessException("No existe una ubicacion configurada para BODEGA_PT.");
        }
        return pt;
    }

    private String reversalGroupKey(ProductInventoryKardex row) {
        return row.getProductId() + "|" + row.getLocationId() + "|" + row.getColorId()
                + "|" + ProductInventorySizesJson.normalizeKey(row.getSizeLabel())
                + "|" + row.getReferenceLineId();
    }

    /**
     * Lee la fila con bloqueo de escritura: dos descargas simultáneas sobre el mismo producto y
     * bodega se serializan en lugar de pisarse y perder una de las dos.
     */
    private Optional<ProductInventoryLocation> findRowForUpdate(Long productId, Long locationId, Long colorId) {
        Optional<ProductInventoryLocation> row = productInventoryLocationRepository
                .findWithLockByProductIdAndLocationIdAndColorId(productId, locationId, colorId);
        row.ifPresent(this::refreshUnderLock);
        return row;
    }

    /**
     * Si la fila ya se había leído en esta transacción (p. ej. getAvailableQuantity antes de descontar),
     * Hibernate devuelve esa copia sin releerla aunque el SELECT ... FOR UPDATE haya esperado a otra
     * transacción: se descontaba sobre la cantidad vieja y se perdía una de las dos salidas. Se vuelve
     * a leer ya con el candado para que la validación y el descuento usen la cantidad real.
     */
    private void refreshUnderLock(ProductInventoryLocation row) {
        if (entityManager != null && entityManager.contains(row)) {
            entityManager.refresh(row, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        }
    }

    private BigDecimal readQuantity(Long productId, Long locationId, Long colorId) {
        return productInventoryLocationRepository
                .findByProductIdAndLocationIdAndColorId(productId, locationId, colorId)
                .map(pil -> pil.getQuantity() != null ? pil.getQuantity() : BigDecimal.ZERO)
                .orElse(BigDecimal.ZERO);
    }

    /**
     * Ningún cincho sale de bodega sin talla (envíos, ventas en línea, OPC): sin ella el stock por
     * talla queda descuadrado o la salida se pierde en silencio.
     */
    private void assertSizeProvidedWhenRequired(Long productId, String sizeLabel) throws BusinessException {
        if (!ProductInventorySizesJson.normalizeKey(sizeLabel).isEmpty()) {
            return;
        }
        ProductEntity product = productRepository.findById(productId).orElse(null);
        if (!CinchoProductUtils.isFossCinchoProduct(product) && !CinchoProductUtils.isCinchoLineForProduction(product)) {
            return;
        }
        String name = product != null && product.getCode() != null ? product.getCode() : "#" + productId;
        throw new BusinessException("El cincho " + name
                + " debe llevar talla en el documento para descargar bodega.");
    }

    /**
     * Resuelve la variante de color cuando el documento no la trae (envíos legacy) y el producto
     * tiene una única variante en las bodegas de despacho. Con varias variantes se respeta el null
     * recibido y la descarga fallará de forma visible en vez de descontar la fila equivocada.
     */
    public Long resolveDispatchColorId(Long productId, Long colorId) throws BusinessException {
        if (colorId != null) {
            return colorId;
        }
        List<Long> dispatchLocationIds = getDispatchSourceWarehouses().stream()
                .map(LocationEntity::getId)
                .collect(Collectors.toList());
        List<ProductInventoryLocation> rows = productInventoryLocationRepository.findByProductId(productId).stream()
                .filter(pil -> dispatchLocationIds.contains(pil.getLocationId()))
                .collect(Collectors.toList());
        if (rows.stream().anyMatch(pil -> pil.getColorId() == null)) {
            return null;
        }
        List<Long> distinctColors = rows.stream()
                .map(ProductInventoryLocation::getColorId)
                .distinct()
                .collect(Collectors.toList());
        return distinctColors.size() == 1 ? distinctColors.get(0) : null;
    }

    private LocationEntity findBodegaPtLocation() {
        Optional<InventoryLocationTypeEntity> bodegaType =
                inventoryLocationTypeRepository.findByCodeAndIsActiveTrue("BODEGA_PT");
        if (bodegaType.isEmpty()) {
            return null;
        }
        return locationRepository.findAll().stream()
                .filter(loc -> "BODEGA_PT".equalsIgnoreCase(loc.getCode()))
                .findFirst()
                .orElse(null);
    }

    /**
     * Obtiene el inventario de un producto en una ubicación específica
     */
    public ProductInventoryLocationResponse getInventoryByProductAndLocation(Long productId, Long locationId) 
            throws ResourceNotFoundException {
        // Para compatibilidad: cuando no se especifica color, buscar específicamente color_id = NULL
        return getInventoryByProductAndLocationAndColor(productId, locationId, null);
    }

    /**
     * Obtiene el inventario de un producto en una ubicación específica con color
     */
    public ProductInventoryLocationResponse getInventoryByProductAndLocationAndColor(
            Long productId, Long locationId, Long colorId) 
            throws ResourceNotFoundException {
        ProductInventoryLocation entity = productInventoryLocationRepository
                .findByProductIdAndLocationIdAndColorId(productId, locationId, colorId)
                .orElse(null);
        
        // Si no existe, retornar con cantidad 0
        if (entity == null) {
            ProductEntity product = productRepository.findById(productId).orElse(null);
            LocationEntity location = locationRepository.findById(locationId).orElse(null);
            return createEmptyProductInventoryResponse(productId, locationId, product, location);
        }
        
        return toProductInventoryLocationResponse(entity);
    }

    /**
     * Obtiene todo el inventario de un producto (suma de todas las ubicaciones)
     */
    public List<ProductInventoryLocationResponse> getInventoryByProduct(Long productId) {
        List<ProductInventoryLocation> entities = productInventoryLocationRepository.findByProductId(productId);
        return entities.stream()
                .map(this::toProductInventoryLocationResponse)
                .collect(Collectors.toList());
    }

    /**
     * Obtiene todo el inventario de una ubicación
     * Incluye todos los productos, incluso si no tienen stock (muestra 0)
     */
    public List<ProductInventoryLocationResponse> getInventoryByLocation(Long locationId) {
        // Obtener inventario existente para esta ubicación
        List<ProductInventoryLocation> existingInventory = productInventoryLocationRepository.findByLocationId(locationId);
        
        // Si NO hay registros, devolver lista vacía (hasta que se presione "Actualizar Inventario")
        if (existingInventory.isEmpty()) {
            return new java.util.ArrayList<>();
        }
        
        // Obtener todos los productos
        List<ProductEntity> allProducts = productRepository.findAll();
        
        // Para soportar variantes de color: puede haber múltiples registros por productId en la misma ubicación.
        // Esta vista devuelve 1 fila por producto (sumando todas sus variantes de color).
        java.util.Map<Long, BigDecimal> quantityByProductId = existingInventory.stream()
                .collect(Collectors.groupingBy(
                        ProductInventoryLocation::getProductId,
                        Collectors.mapping(
                                pil -> pil.getQuantity() != null ? pil.getQuantity() : BigDecimal.ZERO,
                                Collectors.reducing(BigDecimal.ZERO, BigDecimal::add)
                        )
                ));
        
        // Obtener la ubicación
        LocationEntity location = locationRepository.findById(locationId).orElse(null);
        
        // Crear respuesta incluyendo TODOS los productos
        // Si no tiene registro en inventario, mostrar con cantidad 0 (NO crear registro automáticamente)
        return allProducts.stream()
                .map(product -> {
                    BigDecimal qty = quantityByProductId.get(product.getId());
                    if (qty != null) {
                        // Producto tiene inventario (posiblemente por variantes). Devolver agregado.
                        ProductInventoryLocationResponse resp = createEmptyProductInventoryResponse(product.getId(), locationId, product, location);
                        resp.setQuantity(qty);
                        return resp;
                    } else {
                        // Producto no tiene inventario, mostrar con cantidad 0 (sin crear registro)
                        return createEmptyProductInventoryResponse(product.getId(), locationId, product, location);
                    }
                })
                .collect(Collectors.toList());
    }

    /**
     * Obtiene el inventario de una ubicación SIN AGRUPAR (incluye variantes por color).
     * Devuelve 1 fila por (productId, locationId, colorId).
     */
    public List<ProductInventoryLocationResponse> getInventoryByLocationVariants(Long locationId) {
        List<ProductInventoryLocation> existingInventory = productInventoryLocationRepository.findByLocationId(locationId);
        return existingInventory.stream()
                .map(this::toProductInventoryLocationResponse)
                .collect(Collectors.toList());
    }

    /**
     * Obtiene todo el inventario (todas las ubicaciones)
     * Incluye todos los productos en todas las ubicaciones, incluso si no tienen stock (muestra 0)
     */
    public List<ProductInventoryLocationResponse> getAllInventory() {
        // Obtener todos los productos
        List<ProductEntity> allProducts = productRepository.findAll();
        
        // Obtener todas las ubicaciones
        List<LocationEntity> allLocations = locationRepository.findAll();
        
        // Obtener todo el inventario existente
        List<ProductInventoryLocation> existingInventory = productInventoryLocationRepository.findAll();
        
        // Para soportar variantes de color: puede haber múltiples registros por (productId, locationId).
        // Esta vista devuelve 1 fila por (productId, locationId) (sumando todas sus variantes).
        java.util.Map<String, BigDecimal> quantityByProductLocation = existingInventory.stream()
                .collect(Collectors.groupingBy(
                        pil -> pil.getProductId() + "_" + pil.getLocationId(),
                        Collectors.mapping(
                                pil -> pil.getQuantity() != null ? pil.getQuantity() : BigDecimal.ZERO,
                                Collectors.reducing(BigDecimal.ZERO, BigDecimal::add)
                        )
                ));
        
        // Crear respuesta: todos los productos en todas las ubicaciones
        List<ProductInventoryLocationResponse> result = new java.util.ArrayList<>();
        
        for (ProductEntity product : allProducts) {
            for (LocationEntity location : allLocations) {
                String key = product.getId() + "_" + location.getId();
                BigDecimal qty = quantityByProductLocation.get(key);
                ProductInventoryLocationResponse resp = createEmptyProductInventoryResponse(product.getId(), location.getId(), product, location);
                if (qty != null) {
                    resp.setQuantity(qty);
                }
                result.add(resp);
            }
        }
        
        return result;
    }

    /**
     * Crea o actualiza el inventario de un producto en una ubicación
     */
    public ProductInventoryLocationResponse createOrUpdateInventory(ProductInventoryLocationRequest request) 
            throws ResourceNotFoundException, BusinessException {
        // Validar que el producto existe
        if (!productRepository.existsById(request.getProductId())) {
            throw new ResourceNotFoundException("Product", request.getProductId());
        }

        // Validar que la ubicación existe
        if (!locationRepository.existsById(request.getLocationId())) {
            throw new ResourceNotFoundException("Location", request.getLocationId());
        }

        kioskInventoryGuard.assertSupervisorMayModifyKioskInventory(request.getLocationId());
        if (isKioskLocationId(request.getLocationId())) {
            throw new BusinessException(
                    "El inventario de kiosko solo se guarda en kiosco_stock. No use product_inventory_location para kioskos.");
        }

        // Buscar si ya existe - SIEMPRE considerar color_id (incluso si es null)
        // Esto es importante porque la restricción única incluye color_id
        Optional<ProductInventoryLocation> existing = productInventoryLocationRepository
                .findByProductIdAndLocationIdAndColorId(
                        request.getProductId(), 
                        request.getLocationId(),
                        request.getColorId()); // Puede ser null, pero se busca específicamente con null

        ProductInventoryLocation entity;
        if (existing.isPresent()) {
            entity = existing.get();
            if (request.getSizes() != null && !request.getSizes().isEmpty()) {
                ProductEntity product = productRepository.findById(request.getProductId()).orElse(null);
                if (!CinchoProductUtils.isFossCinchoProduct(product)) {
                    throw new BusinessException("El desglose por tallas solo aplica a productos cincho FOSS.");
                }
                Map<String, BigDecimal> m = normalizeSizesMap(request.getSizes());
                entity.setSizesData(ProductInventorySizesJson.serialize(m));
                entity.setQuantity(ProductInventorySizesJson.sum(m));
            } else {
                entity.setQuantity(request.getQuantity());
            }
            if (request.getColorId() != null) {
                entity.setColorId(request.getColorId());
            }
        } else {
            if (request.getSizes() != null && !request.getSizes().isEmpty()) {
                ProductEntity product = productRepository.findById(request.getProductId()).orElse(null);
                if (!CinchoProductUtils.isFossCinchoProduct(product)) {
                    throw new BusinessException("El desglose por tallas solo aplica a productos cincho FOSS.");
                }
                Map<String, BigDecimal> m = normalizeSizesMap(request.getSizes());
                entity = ProductInventoryLocation.builder()
                        .productId(request.getProductId())
                        .locationId(request.getLocationId())
                        .colorId(request.getColorId())
                        .quantity(ProductInventorySizesJson.sum(m))
                        .sizesData(ProductInventorySizesJson.serialize(m))
                        .build();
            } else {
                entity = ProductInventoryLocation.builder()
                        .productId(request.getProductId())
                        .locationId(request.getLocationId())
                        .colorId(request.getColorId())
                        .quantity(request.getQuantity())
                        .build();
            }
        }

        ProductInventoryLocation saved = productInventoryLocationRepository.save(entity);
        return toProductInventoryLocationResponse(saved);
    }

    /**
     * Actualiza el inventario (incrementa o decrementa)
     * SIEMPRE considera colorId para soportar variantes de color
     */
    public ProductInventoryLocationResponse updateInventory(ProductInventoryUpdateRequest request) 
            throws ResourceNotFoundException, BusinessException {
        if (isKioskLocationId(request.getLocationId())) {
            throw new BusinessException(
                    "El inventario de kiosko solo se guarda en kiosco_stock. No use product_inventory_location para kioskos.");
        }
        // SIEMPRE usar el método que considera colorId (incluso si es null)
        // SIEMPRE usar el método que considera colorId (incluso si es null)
        ProductInventoryLocation entity = productInventoryLocationRepository
                .findByProductIdAndLocationIdAndColorId(
                    request.getProductId(), 
                    request.getLocationId(),
                    request.getColorId()) // Puede ser null, pero se busca específicamente con null
                .orElseThrow(() -> new ResourceNotFoundException(
                    "Product Inventory Location", 
                    "Product: " + request.getProductId() + 
                    ", Location: " + request.getLocationId() + 
                    (request.getColorId() != null ? ", Color: " + request.getColorId() : ", Color: NULL")));

        entity.setQuantity(request.getQuantity());
        ProductInventoryLocation saved = productInventoryLocationRepository.save(entity);

        return toProductInventoryLocationResponse(saved);
    }

    /**
     * Incrementa el inventario de un producto en una ubicación
     */
    public ProductInventoryLocationResponse incrementInventory(Long productId, Long locationId, BigDecimal quantity) 
            throws ResourceNotFoundException, BusinessException {
        return incrementInventory(productId, locationId, null, quantity, null, null, null, null, null);
    }

    /**
     * Incrementa el inventario de un producto en una ubicación considerando variantes de color
     */
    public ProductInventoryLocationResponse incrementInventory(Long productId, Long locationId, Long colorId, BigDecimal quantity)
            throws ResourceNotFoundException, BusinessException {
        return incrementInventory(productId, locationId, colorId, quantity, null, null, null, null, null);
    }

    /**
     * Incrementa el inventario de un producto en una ubicación con FIFO
     */
    public ProductInventoryLocationResponse incrementInventory(
            Long productId, 
            Long locationId, 
            Long colorId,
            BigDecimal quantity,
            BigDecimal unitCost,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description) 
            throws ResourceNotFoundException, BusinessException {
        return incrementInventory(productId, locationId, colorId, quantity, unitCost, referenceType, referenceId, referenceNumber, description, null);
    }

    /**
     * Incrementa inventario; para cinchos FOSS con desglose por talla use {@code sizeKey}.
     */
    public ProductInventoryLocationResponse incrementInventory(
            Long productId, 
            Long locationId, 
            Long colorId,
            BigDecimal quantity,
            BigDecimal unitCost,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description,
            String sizeKey) 
            throws ResourceNotFoundException, BusinessException {
        if (isKioskLocationId(locationId)) {
            return skipKioskProductInventoryWrite(productId, locationId, colorId);
        }
        if (!productRepository.existsById(productId)) {
            throw new ResourceNotFoundException("Product", productId);
        }
        ProductEntity product = productRepository.findById(productId).orElse(null);
        Optional<ProductInventoryLocation> existing = findRowForUpdate(productId, locationId, colorId);

        ProductInventoryLocation entity;
        if (existing.isPresent()) {
            entity = existing.get();
            applyFossIncrementToEntity(entity, product, quantity, sizeKey);
        } else {
            entity = ProductInventoryLocation.builder()
                    .productId(productId)
                    .locationId(locationId)
                    .colorId(colorId)
                    .quantity(BigDecimal.ZERO)
                    .build();
            applyFossIncrementToEntity(entity, product, quantity, sizeKey);
        }

        ProductInventoryLocation saved = productInventoryLocationRepository.save(entity);
        
        // Crear lote FIFO para esta entrada
        if (unitCost != null && quantity.compareTo(BigDecimal.ZERO) > 0) {
            Long currentUserId = securityUtil != null ? securityUtil.getCurrentUserId() : null;
            ProductFifoBatch fifoBatch = ProductFifoBatch.builder()
                    .productId(productId)
                    .locationId(locationId)
                    .colorId(colorId)
                    .entryDate(LocalDateTime.now())
                    .quantityOriginal(quantity)
                    .quantityAvailable(quantity)
                    .unitCost(unitCost)
                    .referenceType(referenceType)
                    .referenceId(referenceId)
                    .referenceNumber(referenceNumber)
                    .description(description)
                    .createdBy(currentUserId)
                    .build();
            productFifoBatchRepository.save(fifoBatch);
        }
        
        return toProductInventoryLocationResponse(saved);
    }

    /**
     * Decrementa el inventario de un producto en una ubicación
     */
    public ProductInventoryLocationResponse decrementInventory(Long productId, Long locationId, BigDecimal quantity) 
            throws ResourceNotFoundException, BusinessException {
        return decrementInventory(productId, locationId, null, quantity, null, null, null, null, null);
    }

    /**
     * Decrementa el inventario de un producto en una ubicación con FIFO
     */
    public ProductInventoryLocationResponse decrementInventory(
            Long productId, 
            Long locationId, 
            Long colorId,
            BigDecimal quantity,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description) 
            throws ResourceNotFoundException, BusinessException {
        return decrementInventory(productId, locationId, colorId, quantity, referenceType, referenceId, referenceNumber, description, null);
    }

    public ProductInventoryLocationResponse decrementInventory(
            Long productId, 
            Long locationId, 
            Long colorId,
            BigDecimal quantity,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description,
            String sizeKey) 
            throws ResourceNotFoundException, BusinessException {
        return decrementInventory(productId, locationId, colorId, quantity, referenceType, referenceId,
                referenceNumber, description, sizeKey, null);
    }

    public ProductInventoryLocationResponse decrementInventory(
            Long productId,
            Long locationId,
            Long colorId,
            BigDecimal quantity,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description,
            String sizeKey,
            String kardexMovementType)
            throws ResourceNotFoundException, BusinessException {
        return decrementInventory(productId, locationId, colorId, quantity, referenceType, referenceId,
                referenceNumber, description, sizeKey, kardexMovementType, null);
    }

    /**
     * Decrementa inventario en una ubicación. {@code referenceLineId} identifica la línea del
     * documento y evita que dos tallas del mismo producto+color se confundan entre sí.
     */
    public ProductInventoryLocationResponse decrementInventory(
            Long productId,
            Long locationId,
            Long colorId,
            BigDecimal quantity,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description,
            String sizeKey,
            String kardexMovementType,
            Long referenceLineId)
            throws ResourceNotFoundException, BusinessException {
        if (isKioskLocationId(locationId)) {
            return skipKioskProductInventoryWrite(productId, locationId, colorId);
        }
        applyDecrementToLocation(productId, locationId, colorId, quantity, referenceType, referenceId,
                referenceNumber, description, sizeKey, kardexMovementType, referenceLineId);
        return toProductInventoryLocationResponse(productInventoryLocationRepository
                .findByProductIdAndLocationIdAndColorId(productId, locationId, colorId)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "Product Inventory Location",
                        "Product: " + productId +
                        ", Location: " + locationId +
                        (colorId != null ? ", Color: " + colorId : ", Color: NULL"))));
    }

    /**
     * Misma lógica que {@link #decrementInventory} pero en transacción nueva.
     * Si falla (p.ej. legado desfasado), no marca rollback-only la TX del caller
     * (evita UnexpectedRollbackException en ventas POS / sync kiosco).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public ProductInventoryLocationResponse decrementInventoryIsolated(
            Long productId,
            Long locationId,
            Long colorId,
            BigDecimal quantity,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description,
            String sizeKey)
            throws ResourceNotFoundException, BusinessException {
        return decrementInventory(
                productId, locationId, colorId, quantity, referenceType, referenceId,
                referenceNumber, description, sizeKey);
    }

    /**
     * Misma lógica que {@link #incrementInventory} en transacción nueva (best-effort sync).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public ProductInventoryLocationResponse incrementInventoryIsolated(
            Long productId,
            Long locationId,
            Long colorId,
            BigDecimal quantity,
            BigDecimal unitCost,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description,
            String sizeKey)
            throws ResourceNotFoundException, BusinessException {
        return incrementInventory(
                productId, locationId, colorId, quantity, unitCost, referenceType, referenceId,
                referenceNumber, description, sizeKey);
    }

    /**
     * Misma lógica que {@link #createOrUpdateInventory} en transacción nueva (alineación legado).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public ProductInventoryLocationResponse createOrUpdateInventoryIsolated(
            ProductInventoryLocationRequest request)
            throws ResourceNotFoundException, BusinessException {
        return createOrUpdateInventory(request);
    }

    /**
     * Aplica el decremento y devuelve las unidades realmente descontadas: cero cuando el movimiento
     * de esa línea ya estaba registrado en esta ubicación. Quien llama debe usar este valor en lugar
     * de asumir que se consumió todo lo solicitado.
     */
    private BigDecimal applyDecrementToLocation(
            Long productId,
            Long locationId,
            Long colorId,
            BigDecimal quantity,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description,
            String sizeKey,
            String kardexMovementType,
            Long referenceLineId)
            throws ResourceNotFoundException, BusinessException {
        ProductInventoryLocation entity = findRowForUpdate(productId, locationId, colorId)
                .orElseThrow(() -> new ResourceNotFoundException(
                    "Product Inventory Location",
                    "Product: " + productId +
                    ", Location: " + locationId +
                    (colorId != null ? ", Color: " + colorId : ", Color: NULL")));

        String movementType = (kardexMovementType != null && !kardexMovementType.isBlank())
                ? kardexMovementType
                : referenceType;

        if (quantity != null && quantity.compareTo(BigDecimal.ZERO) > 0
                && referenceType != null && !referenceType.isBlank()
                && referenceId != null) {
            // Neto y no mera existencia: tras revertir un envío el neto vuelve a cero y la línea
            // puede volver a descargarse, cosa que un simple "ya existe el movimiento" impedía.
            BigDecimal alreadyHere = getNetConsumedForLine(
                    referenceType, referenceId, movementType, productId, locationId, colorId, referenceLineId);
            if (alreadyHere.compareTo(quantity) >= 0) {
                return BigDecimal.ZERO;
            }
        }

        ProductEntity product = productRepository.findById(productId).orElse(null);
        BigDecimal quantityBefore = entity.getQuantity() != null ? entity.getQuantity() : BigDecimal.ZERO;

        applyFossDecrementToEntity(entity, product, quantity, sizeKey);

        BigDecimal quantityAfter = entity.getQuantity() != null ? entity.getQuantity() : BigDecimal.ZERO;
        productInventoryLocationRepository.save(entity);

        // Consumir lotes FIFO (más antiguos primero) y calcular costo promedio
        BigDecimal remainingQuantity = quantity;
        BigDecimal totalCost = BigDecimal.ZERO;
        BigDecimal totalQuantityConsumed = BigDecimal.ZERO;
        
        List<ProductFifoBatch> availableBatches = productFifoBatchRepository
                .findAvailableBatchesByProductAndLocationAndColor(productId, locationId, colorId);
        
        LocalDateTime oldestBatchDate = null;
        LocalDateTime newestBatchDate = null;
        
        for (ProductFifoBatch batch : availableBatches) {
            if (remainingQuantity.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }
            
            BigDecimal quantityToConsume = remainingQuantity.min(batch.getQuantityAvailable());
            BigDecimal batchCost = quantityToConsume.multiply(batch.getUnitCost());
            
            totalCost = totalCost.add(batchCost);
            totalQuantityConsumed = totalQuantityConsumed.add(quantityToConsume);
            
            // Guardar información del lote para la descripción
            if (oldestBatchDate == null || batch.getEntryDate().isBefore(oldestBatchDate)) {
                oldestBatchDate = batch.getEntryDate();
            }
            if (newestBatchDate == null || batch.getEntryDate().isAfter(newestBatchDate)) {
                newestBatchDate = batch.getEntryDate();
            }
            
            // Reducir cantidad disponible del lote
            batch.setQuantityAvailable(batch.getQuantityAvailable().subtract(quantityToConsume));
            productFifoBatchRepository.save(batch);
            
            remainingQuantity = remainingQuantity.subtract(quantityToConsume);
        }
        
        // Si no hay suficiente inventario en lotes FIFO, permitir la operación pero sin consumir lotes
        // Esto puede pasar en transferencias o ajustes donde el inventario existe pero no hay lotes FIFO registrados
        // En este caso, el costo se calculará como null y se registrará en el kardex sin costo FIFO
        if (remainingQuantity.compareTo(BigDecimal.ZERO) > 0) {
            // No lanzar error, solo registrar que no se pudo consumir completamente de lotes FIFO
            // El inventario se decrementa de todas formas
        }

        // Registrar kardex (salida = cantidad negativa). El candado de idempotencia ya se evaluó
        // arriba, así que aquí siempre se escribe: si la fila faltara, el neto de la línea quedaría
        // en cero y un reintento volvería a descontar el mismo stock.
        if (quantity != null && quantity.compareTo(BigDecimal.ZERO) > 0
                && referenceType != null && !referenceType.isBlank()
                && referenceId != null) {
            try {
                recordMovement(
                        productId,
                        locationId,
                        colorId,
                        movementType,
                        quantity.negate(),
                        quantityBefore,
                        quantityAfter,
                        null,
                        referenceType,
                        referenceId,
                        referenceNumber,
                        description,
                        sizeKey,
                        referenceLineId
                );
            } catch (ResourceNotFoundException e) {
                throw new BusinessException(
                        "No se pudo registrar el movimiento de kardex de la salida; se revierte la operación: "
                                + e.getMessage());
            }
        }

        return quantity;
    }

    public boolean hasProductKardexMovement(
            String referenceType,
            Long referenceId,
            String movementType,
            Long productId,
            Long locationId,
            Long colorId) {
        if (referenceType == null || referenceId == null || movementType == null) {
            return false;
        }
        return productInventoryKardexRepository.existsMovement(
                referenceType, referenceId, movementType, productId, locationId, colorId);
    }

    public boolean hasProductKardexMovement(
            String referenceType,
            Long referenceId,
            String movementType,
            Long productId,
            Long locationId,
            Long colorId,
            String referenceNumber) {
        if (referenceNumber == null || referenceNumber.isBlank()) {
            return hasProductKardexMovement(referenceType, referenceId, movementType, productId, locationId, colorId);
        }
        return productInventoryKardexRepository.existsMovementWithReferenceNumber(
                referenceType, referenceId, movementType, productId, locationId, colorId, referenceNumber);
    }

    public void recordProductMovementIfAbsent(
            Long productId,
            Long locationId,
            Long colorId,
            String movementType,
            BigDecimal quantity,
            BigDecimal quantityBefore,
            BigDecimal quantityAfter,
            BigDecimal unitCost,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description) throws ResourceNotFoundException {
        if (referenceType != null && referenceId != null
                && hasProductKardexMovement(referenceType, referenceId, movementType, productId, locationId, colorId)) {
            return;
        }
        recordMovement(productId, locationId, colorId, movementType, quantity, quantityBefore, quantityAfter,
                unitCost, referenceType, referenceId, referenceNumber, description);
    }

    // ========== KARDEX ==========

    /**
     * Registra un movimiento en el kardex de productos
     */
    public ProductInventoryKardexResponse recordMovement(
            Long productId,
            Long locationId,
            String movementType,
            BigDecimal quantity,
            BigDecimal quantityBefore,
            BigDecimal quantityAfter,
            BigDecimal unitCost,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description) throws ResourceNotFoundException {
        return recordMovement(productId, locationId, null, movementType, quantity, quantityBefore, quantityAfter, 
                unitCost, referenceType, referenceId, referenceNumber, description);
    }

    /**
     * Registra un movimiento en el kardex de productos (con color)
     */
    public ProductInventoryKardexResponse recordMovement(
            Long productId,
            Long locationId,
            Long colorId,
            String movementType,
            BigDecimal quantity,
            BigDecimal quantityBefore,
            BigDecimal quantityAfter,
            BigDecimal unitCost,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description) throws ResourceNotFoundException {
        return recordMovement(productId, locationId, colorId, movementType, quantity, quantityBefore,
                quantityAfter, unitCost, referenceType, referenceId, referenceNumber, description, null, null);
    }

    /**
     * Registra un movimiento en el kardex dejando trazada la talla y la línea del documento, que es
     * lo que permite revertir la salida exacta y distinguir tallas dentro del mismo documento.
     */
    public ProductInventoryKardexResponse recordMovement(
            Long productId,
            Long locationId,
            Long colorId,
            String movementType,
            BigDecimal quantity,
            BigDecimal quantityBefore,
            BigDecimal quantityAfter,
            BigDecimal unitCost,
            String referenceType,
            Long referenceId,
            String referenceNumber,
            String description,
            String sizeLabel,
            Long referenceLineId) throws ResourceNotFoundException {

        // Validar que el producto existe
        if (!productRepository.existsById(productId)) {
            throw new ResourceNotFoundException("Product", productId);
        }

        // Validar que la ubicación existe
        if (!locationRepository.existsById(locationId)) {
            throw new ResourceNotFoundException("Location", locationId);
        }

        // Si es una salida y no se proporciona unitCost, calcular usando FIFO
        // NOTA: Este método solo calcula el costo FIFO basado en lotes disponibles
        // Los lotes deben ser consumidos previamente por decrementInventory
        BigDecimal finalUnitCost = unitCost;
        String fifoDescription = description != null ? description : "";
        if (unitCost == null && quantity != null && quantity.compareTo(BigDecimal.ZERO) < 0) {
            // Es una salida, calcular costo FIFO basado en lotes disponibles
            // (Los lotes ya deberían haber sido consumidos por decrementInventory)
            BigDecimal remainingQuantity = quantity.abs();
            BigDecimal totalCost = BigDecimal.ZERO;
            BigDecimal totalQuantityConsumed = BigDecimal.ZERO;
            
            // Obtener lotes disponibles para calcular el costo promedio
            // Nota: Estos lotes pueden ya haber sido parcialmente consumidos
            List<ProductFifoBatch> availableBatches = productFifoBatchRepository
                    .findAvailableBatchesByProductAndLocationAndColor(productId, locationId, colorId);
            
            // Si no hay lotes disponibles, buscar todos los lotes (incluyendo agotados)
            // para calcular el costo basado en los lotes más antiguos que existían
            if (availableBatches.isEmpty()) {
                availableBatches = productFifoBatchRepository
                        .findByProductIdAndLocationIdAndColorIdOrderByEntryDateAscIdAsc(productId, locationId, colorId);
            }
            
            LocalDateTime oldestBatchDate = null;
            LocalDateTime newestBatchDate = null;
            
            for (ProductFifoBatch batch : availableBatches) {
                if (remainingQuantity.compareTo(BigDecimal.ZERO) <= 0) {
                    break;
                }
                
                BigDecimal quantityToConsume = remainingQuantity.min(
                    batch.getQuantityAvailable().max(BigDecimal.ZERO));
                if (quantityToConsume.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                
                BigDecimal batchCost = quantityToConsume.multiply(batch.getUnitCost());
                
                totalCost = totalCost.add(batchCost);
                totalQuantityConsumed = totalQuantityConsumed.add(quantityToConsume);
                
                // Guardar información del lote para la descripción
                if (oldestBatchDate == null || batch.getEntryDate().isBefore(oldestBatchDate)) {
                    oldestBatchDate = batch.getEntryDate();
                }
                if (newestBatchDate == null || batch.getEntryDate().isAfter(newestBatchDate)) {
                    newestBatchDate = batch.getEntryDate();
                }
                
                remainingQuantity = remainingQuantity.subtract(quantityToConsume);
            }
            
            if (totalQuantityConsumed.compareTo(BigDecimal.ZERO) > 0) {
                finalUnitCost = totalCost.divide(totalQuantityConsumed, 2, java.math.RoundingMode.HALF_UP);
                
                // Agregar información FIFO a la descripción
                if (oldestBatchDate != null) {
                    String fifoInfo = String.format(" [FIFO: Lotes desde %s hasta %s]",
                        oldestBatchDate.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy")),
                        newestBatchDate.format(java.time.format.DateTimeFormatter.ofPattern("dd/MM/yyyy")));
                    fifoDescription = fifoDescription + (fifoDescription.isEmpty() ? "" : " ") + fifoInfo;
                }
            }
        }

        BigDecimal totalCost = null;
        if (finalUnitCost != null && quantity != null) {
            totalCost = finalUnitCost.multiply(quantity.abs());
        }

        Long createdBy = securityUtil != null ? securityUtil.getCurrentUserId() : null;

        String normalizedSize = ProductInventorySizesJson.normalizeKey(sizeLabel);

        ProductInventoryKardex entity = ProductInventoryKardex.builder()
                .productId(productId)
                .locationId(locationId)
                .colorId(colorId)
                .sizeLabel(normalizedSize.isEmpty() ? null : normalizedSize)
                .referenceLineId(referenceLineId)
                .movementType(movementType)
                .quantity(quantity)
                .quantityBefore(quantityBefore)
                .quantityAfter(quantityAfter)
                .unitCost(finalUnitCost)
                .totalCost(totalCost)
                .referenceType(referenceType)
                .referenceId(referenceId)
                .referenceNumber(referenceNumber)
                .description(fifoDescription)
                .movementDate(LocalDateTime.now())
                .createdBy(createdBy)
                .build();

        ProductInventoryKardex saved = productInventoryKardexRepository.save(entity);
        return toProductInventoryKardexResponse(saved);
    }

    /**
     * Obtiene el kardex de un producto
     */
    public List<ProductInventoryKardexResponse> getKardexByProduct(Long productId) {
        return toProductInventoryKardexResponses(productInventoryKardexRepository.findByProductId(productId));
    }

    /**
     * Obtiene el kardex de una ubicación
     */
    public List<ProductInventoryKardexResponse> getKardexByLocation(Long locationId) {
        return toProductInventoryKardexResponses(productInventoryKardexRepository.findByLocationId(locationId));
    }

    /**
     * Obtiene el kardex de un producto en una ubicación específica
     */
    public List<ProductInventoryKardexResponse> getKardexByProductAndLocation(Long productId, Long locationId) {
        return toProductInventoryKardexResponses(productInventoryKardexRepository.findByProductIdAndLocationId(productId, locationId));
    }

    /**
     * Obtiene el kardex por tipo de movimiento
     */
    public List<ProductInventoryKardexResponse> getKardexByMovementType(String movementType) {
        return toProductInventoryKardexResponses(productInventoryKardexRepository.findByMovementType(movementType));
    }

    /**
     * Obtiene el kardex por referencia (ej: orden de producción, orden de venta)
     */
    public List<ProductInventoryKardexResponse> getKardexByReference(String referenceType, Long referenceId) {
        return toProductInventoryKardexResponses(productInventoryKardexRepository.findByReferenceTypeAndReferenceId(referenceType, referenceId));
    }

    // ========== CRITICAL INVENTORY ==========

    /**
     * Obtiene el inventario crítico (productos con stock bajo o sin stock)
     */
    public List<CriticalProductInventoryResponse> getCriticalInventory(Long locationId) {
        List<ProductInventoryLocation> inventoryList;
        
        if (locationId != null) {
            inventoryList = productInventoryLocationRepository.findByLocationId(locationId);
        } else {
            inventoryList = productInventoryLocationRepository.findAll();
        }

        return inventoryList.stream()
                .map(entity -> {
                    ProductEntity product = productRepository.findById(entity.getProductId()).orElse(null);
                    if (product == null) {
                        return null;
                    }

                    BigDecimal currentStock = entity.getQuantity();

                    // Verificar si es crítico (sin stock o stock muy bajo)
                    boolean isCritical = false;
                    String priority = "OK";
                    String reason = null;
                    BigDecimal deficit = BigDecimal.ZERO;

                    if (currentStock.compareTo(BigDecimal.ZERO) == 0) {
                        isCritical = true;
                        priority = "CRITICAL";
                        reason = "OUT_OF_STOCK";
                        deficit = BigDecimal.ONE; // Al menos 1 para poder vender
                    } else if (currentStock.compareTo(BigDecimal.valueOf(5)) < 0) {
                        // Stock muy bajo (menos de 5 unidades)
                        isCritical = true;
                        priority = "WARNING";
                        reason = "LOW_STOCK";
                        deficit = BigDecimal.valueOf(5).subtract(currentStock);
                    }

                    if (!isCritical) {
                        return null;
                    }

                    LocationEntity location = locationRepository.findById(entity.getLocationId()).orElse(null);

                    return CriticalProductInventoryResponse.builder()
                            .productId(entity.getProductId())
                            .productCode(product.getCode())
                            .productName(product.getName())
                            .locationId(entity.getLocationId())
                            .locationCode(location != null ? location.getCode() : null)
                            .locationName(location != null ? location.getName() : null)
                            .currentStock(currentStock)
                            .deficit(deficit)
                            .priority(priority)
                            .reason(reason)
                            .build();
                })
                .filter(item -> item != null)
                .collect(Collectors.toList());
    }

    /**
     * Obtiene el inventario agregado de múltiples ubicaciones (suma de todas)
     * Útil para "Todos los Kioskos" o inventarios generales
     */
    public List<ProductInventoryLocationResponse> getAggregatedInventoryByCategory(String category) {
        String categoryUpper = category.toUpperCase();
        List<LocationEntity> categoryLocations;
        
        // Para KIOSKO, usar solo ubicaciones marcadas como kiosko.
        if ("KIOSKO".equals(categoryUpper)) {
            categoryLocations = getKioskLocations();
        } else {
            // Para BODEGA_PT, VENDEDOR, ONLINE: usar inventory_location_type
            LocationEntity location = getOrCreateInventoryLocation(categoryUpper);
            if (location == null) {
                categoryLocations = new java.util.ArrayList<>();
            } else {
                categoryLocations = java.util.Collections.singletonList(location);
            }
        }

        if (categoryLocations.isEmpty()) {
            // Si no hay ubicaciones, devolver lista vacía
            return new java.util.ArrayList<>();
        }
        
        // Obtener inventario de todas las ubicaciones de esta categoría
        List<Long> locationIds = categoryLocations.stream()
                .map(LocationEntity::getId)
                .collect(Collectors.toList());
        
        List<ProductInventoryLocation> allInventory = productInventoryLocationRepository.findAll().stream()
                .filter(inv -> locationIds.contains(inv.getLocationId()))
                .collect(Collectors.toList());
        
        // Si NO hay registros, devolver lista vacía (hasta que se presione "Actualizar Inventario")
        if (allInventory.isEmpty()) {
            return new java.util.ArrayList<>();
        }
        
        // Obtener TODOS los productos (base de datos de productos)
        List<ProductEntity> allProducts = productRepository.findAll();
        
        // Agrupar por producto y sumar cantidades (solo productos que tienen inventario)
        java.util.Map<Long, BigDecimal> aggregatedQuantities = allInventory.stream()
                .collect(Collectors.groupingBy(
                    ProductInventoryLocation::getProductId,
                    Collectors.reducing(
                        BigDecimal.ZERO,
                        ProductInventoryLocation::getQuantity,
                        BigDecimal::add
                    )
                ));
        
        // Usar la primera ubicación como referencia para nombre (o crear una genérica)
        String locationName = categoryLocations.size() == 1 
            ? categoryLocations.get(0).getName()
            : getCategoryDisplayName(category);
        String locationCode = categoryLocations.size() == 1 
            ? categoryLocations.get(0).getCode()
            : category;
        
        // Crear respuesta con TODOS los productos (incluso sin inventario, mostrar cantidad 0)
        // NO crear registros automáticamente, solo mostrar
        return allProducts.stream()
                .map(product -> {
                    BigDecimal totalQuantity = aggregatedQuantities.getOrDefault(product.getId(), BigDecimal.ZERO);
                    
                    return ProductInventoryLocationResponse.builder()
                            .id(null) // No tiene ID único porque es agregado
                            .productId(product.getId())
                            .productCode(product.getCode())
                            .productName(product.getName())
                            .locationId(null) // No tiene locationId único porque es agregado
                            .locationCode(locationCode)
                            .locationName(locationName)
                            .quantity(totalQuantity) // Si no tiene inventario, será 0
                            .createdAt(null)
                            .createdBy(null)
                            .updatedAt(null)
                            .updatedBy(null)
                            .build();
                })
                .collect(Collectors.toList());
    }

    /**
     * Obtiene el inventario de una categoría específica (busca automáticamente la ubicación)
     */
    public List<ProductInventoryLocationResponse> getInventoryByCategory(String category) {
        String categoryUpper = category.toUpperCase();
        
        // Para KIOSKO, esta ruta devuelve el agregado de todas las ubicaciones kiosko.
        // Para una ubicación específica, usar /product-inventory/location/{locationId}.
        if ("KIOSKO".equals(categoryUpper)) {
            return getAggregatedInventoryByCategory(categoryUpper);
        }
        
        // Para BODEGA_PT, VENDEDOR, ONLINE: usar inventory_location_type
        LocationEntity location = getOrCreateInventoryLocation(categoryUpper);
        
        if (location == null) {
            // Si no existe el tipo, devolver lista vacía
            return new java.util.ArrayList<>();
        }

        // Verificar si hay registros en product_inventory_location para esta ubicación
        List<ProductInventoryLocation> existingInventory = productInventoryLocationRepository.findByLocationId(location.getId());
        
        // Si NO hay registros, devolver lista vacía (hasta que se presione "Actualizar Inventario")
        if (existingInventory.isEmpty()) {
            return new java.util.ArrayList<>();
        }

        // Si hay registros, mostrar TODOS los productos (los que tienen inventario con su cantidad, los que no con 0)
        return getInventoryByLocation(location.getId());
    }

    /**
     * Obtiene o crea la ubicación en locations basándose en inventory_location_type
     * Para BODEGA_PT, VENDEDOR, ONLINE
     */
    private LocationEntity getOrCreateInventoryLocation(String categoryCode) {
        Optional<com.fossiles.fossilescorebackend.infrastructure.persistence.entity.InventoryLocationTypeEntity> locationType = inventoryLocationTypeRepository.findByCodeAndIsActiveTrue(categoryCode.toUpperCase());
        
        if (locationType.isEmpty()) {
            return null;
        }
        
        // Buscar si existe en locations
        Optional<LocationEntity> existing = locationRepository.findAll().stream()
                .filter(loc -> locationType.get().getCode().equals(loc.getCode()))
                .findFirst();
        
        if (existing.isPresent()) {
            return existing.get();
        }
        
        // Crear si no existe
        LocationEntity newLocation = LocationEntity.builder()
                .code(locationType.get().getCode())
                .name(locationType.get().getName())
                .categoria(categoryCode.toUpperCase())
                .build();
        return locationRepository.save(newLocation);
    }

    private List<LocationEntity> getKioskLocations() {
        return locationRepository.findByCategoriaIgnoreCaseOrderByNameAsc("KIOSKO");
    }

    private String getCategoryDisplayName(String category) {
        switch (category) {
            case "BODEGA_PT": return "Bodega Producto Terminado";
            case "VENDEDOR": return "Vendedor";
            case "ONLINE": return "Online";
            case "KIOSKO": return "Todos los Kioskos";
            default: return category;
        }
    }

    // ========== INITIALIZE INVENTORY ==========

    /**
     * Inicializa el inventario para todos los productos que no tienen registro
     * Crea registros con cantidad 0 en las ubicaciones de la categoría especificada
     * OPTIMIZADO: Usa batch inserts y consultas optimizadas, filtra por categoría
     * 
     * Lógica:
     * - Si locationId != null: Solo inserta en esa ubicación específica (más rápido)
     * - Si locationId == null y category == "KIOSKO": Inserta en TODAS las ubicaciones con categoria KIOSKO
     * - Si locationId == null y category == "BODEGA_PT"/"VENDEDOR"/"ONLINE": Inserta solo en ubicaciones de esa categoría
     * 
     * @param category Categoría de ubicación (KIOSKO, BODEGA_PT, VENDEDOR, ONLINE) o null para todas
     * @param locationId ID de ubicación específica (opcional, si se proporciona SOLO usa esa ubicación - más rápido)
     * @return Número de registros creados
     */
    public int initializeMissingInventory(String category, Long locationId) throws ResourceNotFoundException {
        // Obtener todos los productos
        List<ProductEntity> allProducts = productRepository.findAll();
        
        // Obtener ubicaciones según la categoría o locationId
        List<LocationEntity> targetLocations;
        if (locationId != null) {
            // Si se proporciona locationId específico, usar solo esa
            LocationEntity location = locationRepository.findById(locationId).orElse(null);
            if (location == null) {
                throw new ResourceNotFoundException("Location", locationId);
            }
            targetLocations = java.util.Collections.singletonList(location);
        } else if (category != null && !category.trim().isEmpty()) {
            String categoryUpper = category.toUpperCase().trim();
            
            // Para KIOSKO, cuando locationId es null (todos los kioskos),
            // usar solo ubicaciones con categoria=KIOSKO.
            if ("KIOSKO".equals(categoryUpper)) {
                targetLocations = getKioskLocations();
            } else {
                // Para BODEGA_PT, VENDEDOR, ONLINE: usar inventory_location_type
                LocationEntity location = getOrCreateInventoryLocation(categoryUpper);
                if (location != null) {
                    targetLocations = java.util.Collections.singletonList(location);
                } else {
                    // Si no existe el tipo, retornar lista vacía
                    targetLocations = new java.util.ArrayList<>();
                }
            }
        } else {
            // Si no hay categoría ni locationId, usar todas (comportamiento por defecto)
            targetLocations = locationRepository.findAll();
        }
        
        if (targetLocations.isEmpty()) {
            return 0; // No hay ubicaciones para procesar
        }
        targetLocations = targetLocations.stream()
                .filter(loc -> !kioskInventoryGuard.isKioskLocation(loc))
                .collect(Collectors.toList());
        if (targetLocations.isEmpty()) {
            return 0;
        }
        
        // OPTIMIZACIÓN: Obtener solo los registros existentes de las ubicaciones objetivo
        List<Long> targetLocationIds = targetLocations.stream()
                .map(LocationEntity::getId)
                .collect(Collectors.toList());
        
        List<ProductInventoryLocation> existingInventory = productInventoryLocationRepository.findAll().stream()
                .filter(inv -> targetLocationIds.contains(inv.getLocationId()))
                .collect(Collectors.toList());
        
        // Crear un Set con las combinaciones existentes para búsqueda O(1)
        java.util.Set<String> existingCombinations = existingInventory.stream()
                .map(inv -> inv.getProductId() + "_" + inv.getLocationId())
                .collect(java.util.stream.Collectors.toSet());
        
        // Preparar lista de nuevos registros para insertar en batch
        java.util.List<ProductInventoryLocation> newInventories = new java.util.ArrayList<>();
        
        for (ProductEntity product : allProducts) {
            for (LocationEntity location : targetLocations) {
                String combination = product.getId() + "_" + location.getId();
                
                // Verificar si ya existe (búsqueda en Set es O(1))
                if (!existingCombinations.contains(combination)) {
                    // Crear registro con cantidad 0
                    ProductInventoryLocation newInventory = ProductInventoryLocation.builder()
                            .productId(product.getId())
                            .productName(product.getName())
                            .locationId(location.getId())
                            .quantity(BigDecimal.ZERO)
                            .build();
                    
                    newInventories.add(newInventory);
                }
            }
        }
        
        // OPTIMIZACIÓN: Insertar todos los registros en batch (mucho más rápido)
        if (!newInventories.isEmpty()) {
            productInventoryLocationRepository.saveAll(newInventories);
        }
        
        return newInventories.size();
    }

    // ========== HELPER METHODS ==========

    private Map<String, BigDecimal> sizesMapForResponse(ProductEntity product, ProductInventoryLocation entity) {
        if (!CinchoProductUtils.isFossCinchoProduct(product)) {
            return null;
        }
        Map<String, BigDecimal> m = ProductInventorySizesJson.parse(entity.getSizesData());
        return m.isEmpty() ? null : new LinkedHashMap<>(m);
    }

    private Map<String, BigDecimal> normalizeSizesMap(Map<String, BigDecimal> raw) {
        return ProductInventorySizesJson.normalizeIncomingMap(raw);
    }

    private void applyFossIncrementToEntity(ProductInventoryLocation entity, ProductEntity product,
            BigDecimal quantity, String sizeKey) throws BusinessException {
        if (quantity == null) {
            throw new BusinessException("Cantidad invalida");
        }
        if (!CinchoProductUtils.isFossCinchoProduct(product)) {
            BigDecimal base = entity.getQuantity() != null ? entity.getQuantity() : BigDecimal.ZERO;
            entity.setQuantity(base.add(quantity));
            return;
        }
        Map<String, BigDecimal> m = ProductInventorySizesJson.parse(entity.getSizesData());
        boolean breakdown = !m.isEmpty();
        String k = ProductInventorySizesJson.normalizeKey(sizeKey);
        if (breakdown || !k.isEmpty()) {
            if (k.isEmpty()) {
                throw new BusinessException("Indique la talla para el ingreso de inventario del cincho FOSS.");
            }
            m.merge(k, quantity, BigDecimal::add);
            ProductInventorySizesJson.removeZeroEntries(m);
            entity.setSizesData(ProductInventorySizesJson.serialize(m));
            entity.setQuantity(ProductInventorySizesJson.sum(m));
            return;
        }
        BigDecimal base = entity.getQuantity() != null ? entity.getQuantity() : BigDecimal.ZERO;
        entity.setQuantity(base.add(quantity));
    }

    private void applyFossDecrementToEntity(ProductInventoryLocation entity, ProductEntity product,
            BigDecimal quantity, String sizeKey) throws BusinessException {
        if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException("Cantidad a descontar invalida");
        }
        if (!CinchoProductUtils.isFossCinchoProduct(product)) {
            BigDecimal cur = entity.getQuantity() != null ? entity.getQuantity() : BigDecimal.ZERO;
            BigDecimal newQ = cur.subtract(quantity);
            if (newQ.compareTo(BigDecimal.ZERO) < 0) {
                throw new BusinessException("No hay suficiente inventario. Disponible: " + cur + ", Solicitado: " + quantity);
            }
            entity.setQuantity(newQ);
            return;
        }
        Map<String, BigDecimal> m = ProductInventorySizesJson.parse(entity.getSizesData());
        if (!m.isEmpty()) {
            String k = ProductInventorySizesJson.normalizeKey(sizeKey);
            if (k.isEmpty()) {
                throw new BusinessException("Indique la talla del cincho FOSS para descontar inventario.");
            }
            BigDecimal have = m.getOrDefault(k, BigDecimal.ZERO);
            if (have.compareTo(quantity) < 0) {
                throw new BusinessException("Stock insuficiente de talla " + k + ". Disponible: " + have.stripTrailingZeros().toPlainString()
                        + ", solicitado: " + quantity.stripTrailingZeros().toPlainString());
            }
            m.put(k, have.subtract(quantity));
            ProductInventorySizesJson.removeZeroEntries(m);
            entity.setSizesData(ProductInventorySizesJson.serialize(m));
            entity.setQuantity(ProductInventorySizesJson.sum(m));
            return;
        }
        BigDecimal cur = entity.getQuantity() != null ? entity.getQuantity() : BigDecimal.ZERO;
        BigDecimal newQ = cur.subtract(quantity);
        if (newQ.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException("No hay suficiente inventario. Disponible: " + cur + ", Solicitado: " + quantity);
        }
        entity.setQuantity(newQ);
    }

    private ProductInventoryLocationResponse toProductInventoryLocationResponse(ProductInventoryLocation entity) {
        ProductEntity product = productRepository.findById(entity.getProductId()).orElse(null);
        LocationEntity location = locationRepository.findById(entity.getLocationId()).orElse(null);
        ColorEntity color = entity.getColorId() != null ? colorRepository.findById(entity.getColorId()).orElse(null) : null;

        return enrichProductCategory(product,
                ProductInventoryLocationResponse.builder()
                .id(entity.getId())
                .productId(entity.getProductId())
                .productCode(product != null ? product.getCode() : null)
                .productName(product != null ? product.getName() : null)
                .min(entity.getMin())
                .locationId(entity.getLocationId())
                .locationCode(location != null ? location.getCode() : null)
                .locationName(location != null ? location.getName() : null)
                .colorId(entity.getColorId())
                .colorName(color != null ? color.getName() : null)
                .quantity(entity.getQuantity())
                .sizes(sizesMapForResponse(product, entity))
                .createdAt(entity.getCreatedAt())
                .createdBy(entity.getCreatedBy())
                .updatedAt(entity.getUpdatedAt())
                .updatedBy(entity.getUpdatedBy())
        ).build();
    }

    private ProductInventoryLocationResponse.ProductInventoryLocationResponseBuilder enrichProductCategory(
            ProductEntity product,
            ProductInventoryLocationResponse.ProductInventoryLocationResponseBuilder builder
    ) {
        if (product == null || product.getCategoryId() == null) {
            return builder.productCategoryId(null).productCategoryName(null);
        }
        Long cid = product.getCategoryId();
        return builder.productCategoryId(cid)
                .productCategoryName(productCategoryRepository.findById(cid)
                        .map(ProductCategoryEntity::getName).orElse(null));
    }

    /**
     * Color guardado en la fila de kardex, o —si es histórico sin color— la única fila de inventario
     * producto+ubicación (evita adivinar si hay varias variantes).
     */
    private Long resolveKardexColorId(ProductInventoryKardex entity) {
        if (entity.getColorId() != null) {
            return entity.getColorId();
        }
        List<ProductInventoryLocation> rows = productInventoryLocationRepository
                .findAllByProductIdAndLocationId(entity.getProductId(), entity.getLocationId());
        if (rows.size() == 1) {
            return rows.get(0).getColorId();
        }
        return null;
    }

    /**
     * Cachés de una consulta de kardex: producto, ubicación, color y lotes se buscan una vez por id o serie,
     * no una vez por fila.
     */
    private final class KardexLookups {
        private final Map<Long, Optional<ProductEntity>> products = new HashMap<>();
        private final Map<Long, Optional<LocationEntity>> locations = new HashMap<>();
        private final Map<Long, Optional<ColorEntity>> colors = new HashMap<>();
        private final Map<String, Optional<Long>> inferredColor = new HashMap<>();
        private final Map<String, List<ProductInventoryKardexResponse.FifoBatchInfo>> lots = new HashMap<>();

        void preload(List<ProductInventoryKardex> rows) {
            Set<Long> productIds = rows.stream().map(ProductInventoryKardex::getProductId).filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            Set<Long> locationIds = rows.stream().map(ProductInventoryKardex::getLocationId).filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            Set<Long> colorIds = rows.stream().map(ProductInventoryKardex::getColorId).filter(Objects::nonNull)
                    .collect(Collectors.toSet());
            productRepository.findAllById(productIds).forEach(p -> products.put(p.getId(), Optional.of(p)));
            locationRepository.findAllById(locationIds).forEach(l -> locations.put(l.getId(), Optional.of(l)));
            colorRepository.findAllById(colorIds).forEach(c -> colors.put(c.getId(), Optional.of(c)));
        }

        ProductEntity product(Long id) {
            return id == null ? null : products.computeIfAbsent(id, productRepository::findById).orElse(null);
        }

        LocationEntity location(Long id) {
            return id == null ? null : locations.computeIfAbsent(id, locationRepository::findById).orElse(null);
        }

        ColorEntity color(Long id) {
            return id == null ? null : colors.computeIfAbsent(id, colorRepository::findById).orElse(null);
        }

        Long colorId(ProductInventoryKardex entity) {
            if (entity.getColorId() != null) {
                return entity.getColorId();
            }
            return inferredColor.computeIfAbsent(entity.getProductId() + "|" + entity.getLocationId(),
                    k -> Optional.ofNullable(resolveKardexColorId(entity))).orElse(null);
        }

        List<ProductInventoryKardexResponse.FifoBatchInfo> lots(Long productId, Long locationId, Long colorId) {
            return lots.computeIfAbsent(productId + "|" + locationId + "|" + colorId, k -> productFifoBatchRepository
                    .findAvailableBatchesByProductAndLocationAndColor(productId, locationId, colorId).stream()
                    .map(batch -> ProductInventoryKardexResponse.FifoBatchInfo.builder()
                            .fechaEntrada(batch.getEntryDate())
                            .cantidad(batch.getQuantityAvailable())
                            .costoUnitario(batch.getUnitCost())
                            .total(batch.getQuantityAvailable().multiply(batch.getUnitCost()))
                            .build())
                    .collect(Collectors.toList()));
        }
    }

    /** Mapea el kardex en lote (sin consultas por fila). */
    private List<ProductInventoryKardexResponse> toProductInventoryKardexResponses(List<ProductInventoryKardex> rows) {
        KardexLookups lookups = new KardexLookups();
        lookups.preload(rows);
        List<ProductInventoryKardexResponse> out = new ArrayList<>(rows.size());
        for (ProductInventoryKardex row : rows) {
            out.add(toProductInventoryKardexResponse(row, lookups));
        }
        return out;
    }

    private ProductInventoryKardexResponse toProductInventoryKardexResponse(ProductInventoryKardex entity) {
        return toProductInventoryKardexResponse(entity, new KardexLookups());
    }

    private ProductInventoryKardexResponse toProductInventoryKardexResponse(ProductInventoryKardex entity,
                                                                           KardexLookups lookups) {
        ProductEntity product = lookups.product(entity.getProductId());
        LocationEntity location = lookups.location(entity.getLocationId());

        Long colorIdForFifoAndName = lookups.colorId(entity);
        ColorEntity color = lookups.color(colorIdForFifoAndName);

        // Separar entradas y salidas para método FIFO
        BigDecimal cantidadEntrada = null;
        BigDecimal costoUnitarioEntrada = null;
        BigDecimal totalEntrada = null;
        BigDecimal cantidadSalida = null;
        BigDecimal costoUnitarioSalida = null;
        BigDecimal totalSalida = null;

        if (entity.getQuantity() != null) {
            if (entity.getQuantity().compareTo(BigDecimal.ZERO) >= 0) {
                // Es una entrada
                cantidadEntrada = entity.getQuantity();
                costoUnitarioEntrada = entity.getUnitCost();
                totalEntrada = entity.getTotalCost();
            } else {
                // Es una salida
                cantidadSalida = entity.getQuantity().abs();
                costoUnitarioSalida = entity.getUnitCost();
                totalSalida = entity.getTotalCost();
            }
        }

        // Lotes FIFO alineados con el color del movimiento (o inferencia conservadora en histórico)
        List<ProductInventoryKardexResponse.FifoBatchInfo> lotesFifo =
                lookups.lots(entity.getProductId(), entity.getLocationId(), colorIdForFifoAndName);

        return ProductInventoryKardexResponse.builder()
                .id(entity.getId())
                .productId(entity.getProductId())
                .productCode(product != null ? product.getCode() : null)
                .productName(product != null ? product.getName() : null)
                .locationId(entity.getLocationId())
                .locationCode(location != null ? location.getCode() : null)
                .locationName(location != null ? location.getName() : null)
                .colorId(entity.getColorId())
                .colorName(color != null ? color.getName() : null)
                .movementType(entity.getMovementType())
                .quantity(entity.getQuantity())
                .quantityBefore(entity.getQuantityBefore())
                .quantityAfter(entity.getQuantityAfter())
                .unitCost(entity.getUnitCost())
                .totalCost(entity.getTotalCost())
                .referenceType(entity.getReferenceType())
                .referenceId(entity.getReferenceId())
                .referenceNumber(entity.getReferenceNumber())
                .description(entity.getDescription())
                .movementDate(entity.getMovementDate())
                .createdAt(entity.getCreatedAt())
                .createdBy(entity.getCreatedBy())
                .cantidadEntrada(cantidadEntrada)
                .costoUnitarioEntrada(costoUnitarioEntrada)
                .totalEntrada(totalEntrada)
                .cantidadSalida(cantidadSalida)
                .costoUnitarioSalida(costoUnitarioSalida)
                .totalSalida(totalSalida)
                .lotesFifo(lotesFifo)
                .build();
    }

    /**
     * Crea una respuesta de inventario vacía (cantidad 0) para un producto que no tiene registro
     */
    private boolean isKioskLocationId(Long locationId) {
        if (locationId == null) {
            return false;
        }
        return kioskInventoryGuard.isKioskLocation(locationRepository.findById(locationId).orElse(null));
    }

    private ProductInventoryLocationResponse skipKioskProductInventoryWrite(
            Long productId,
            Long locationId,
            Long colorId
    ) {
        ProductEntity product = productId == null ? null : productRepository.findById(productId).orElse(null);
        LocationEntity location = locationRepository.findById(locationId).orElse(null);
        ProductInventoryLocationResponse resp = createEmptyProductInventoryResponse(
                productId, locationId, product, location);
        resp.setColorId(colorId);
        return resp;
    }

    private ProductInventoryLocationResponse createEmptyProductInventoryResponse(
            Long productId, 
            Long locationId, 
            ProductEntity product,
            LocationEntity location) {
        return enrichProductCategory(product,
                ProductInventoryLocationResponse.builder()
                .id(null) // No tiene ID porque no existe registro
                .productId(productId)
                .productCode(product != null ? product.getCode() : null)
                .productName(product != null ? product.getName() : null)
                .locationId(locationId)
                .locationCode(location != null ? location.getCode() : null)
                .locationName(location != null ? location.getName() : null)
                .colorId(null)
                .colorName(null)
                .quantity(BigDecimal.ZERO) // Cantidad 0
                .sizes(null)
                .createdAt(null)
                .createdBy(null)
                .updatedAt(null)
                .updatedBy(null)
        ).build();
    }
}


