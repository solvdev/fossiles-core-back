package com.fossiles.fossilescorebackend.application.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.dto.request.OpcShipmentGenerateRequest;
import com.fossiles.fossilescorebackend.application.dto.request.ConfirmReceiptRequest;
import com.fossiles.fossilescorebackend.application.dto.request.PendingShipmentReceiptRequest;
import com.fossiles.fossilescorebackend.application.dto.request.ProductDistributionRequest;
import com.fossiles.fossilescorebackend.application.dto.request.ProductShipmentDestinationRequest;
import com.fossiles.fossilescorebackend.application.dto.request.ProductShipmentObservationsRequest;
import com.fossiles.fossilescorebackend.application.dto.request.KioskReplenishmentDistributionRequest;
import com.fossiles.fossilescorebackend.application.dto.request.ProductShipmentRequest;
import com.fossiles.fossilescorebackend.application.dto.request.ProductShipmentShippingCostRequest;
import com.fossiles.fossilescorebackend.application.dto.request.StandaloneInternalShipmentRequest;
import com.fossiles.fossilescorebackend.application.dto.request.StandaloneKioskShipmentRequest;
import com.fossiles.fossilescorebackend.application.dto.response.DispatchStockPreviewResponse;
import com.fossiles.fossilescorebackend.application.dto.response.ShipmentDispatchStockCheckResponse;
import com.fossiles.fossilescorebackend.application.dto.response.DispatchStockShortageResponse;
import com.fossiles.fossilescorebackend.application.dto.response.ProductDistributionResponse;
import com.fossiles.fossilescorebackend.application.dto.response.ProductInventoryLocationResponse;
import com.fossiles.fossilescorebackend.application.dto.response.ProductShipmentDetailResponse;
import com.fossiles.fossilescorebackend.application.dto.response.ProductShipmentResponse;
import com.fossiles.fossilescorebackend.application.dto.response.ShipmentReceiptInventoryAuditResponse;
import com.fossiles.fossilescorebackend.application.dto.response.ShipmentReceiptRepairResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioscoShipmentReconcileResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioscoShipmentReconcilePreviewResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.util.CinchoSizePricing;
import com.fossiles.fossilescorebackend.application.util.KioskAccessHelper;
import com.fossiles.fossilescorebackend.application.util.KioscoStockDimension;
import com.fossiles.fossilescorebackend.application.util.ProductBrandNames;
import com.fossiles.fossilescorebackend.application.util.ProductCinchoAudience;
import com.fossiles.fossilescorebackend.application.util.ProductCinchoType;
import com.fossiles.fossilescorebackend.application.util.ProductHardwareCondition;
import com.fossiles.fossilescorebackend.infrastructure.util.KioskPosMode;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.*;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.*;
import com.fossiles.fossilescorebackend.infrastructure.util.CinchoProductUtils;
import com.fossiles.fossilescorebackend.infrastructure.util.CinchoSizeKeys;
import com.fossiles.fossilescorebackend.application.util.KioscoInventoryInitRules;
import com.fossiles.fossilescorebackend.infrastructure.util.ProductionOrderItemPricing;
import com.fossiles.fossilescorebackend.infrastructure.util.ProductionPlanningConstants;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(rollbackFor = Exception.class)
public class ProductDistributionService {

    /**
     * Si es true, Preparar envíos marca SENT aunque falte stock en Devoluciones / Bodega PT y solo
     * descuenta lo disponible. Se mantiene en false: enviar sin stock crea inventario en el kiosko
     * que nunca salió de bodega.
     */
    static final boolean SKIP_DISPATCH_STOCK_CHECK = false;

    private static final java.util.Set<String> TERMINAL_SHIPMENT_STATUSES =
            java.util.Set.of("SENT", "DELIVERED", "COMPLETED", "RECEIVED", "CANCELLED");

    private static final String DESTINO_PREFIX = "DESTINO:";
    private static final String DOCUMENT_DATE_TAG = "DOCUMENT_DATE:";
    private static final String OPV_PACKING_TAG = "__OPV_PACKING__:";
    /** Envío interno ENVI sin orden de producción (colaborador, salida PT/Devoluciones). */
    public static final String INTERNAL_ENVI_TAG = "INTERNAL_ENVI:1";
    public static final String REQUEST_TYPE_TAG = "REQUEST_TYPE:";
    /**
     * Envío de reposición que espera producción: se creó en borrador con el faltante de bodega de un kiosco y se
     * confirma cuando la OPK sugerida ya dejó el producto en Bodega PT.
     */
    public static final String PENDING_PRODUCTION_TAG = "PENDING_PRODUCTION:1";
    /** Descripción de las distribuciones MANUAL que antes envolvían un envío directo a kiosco (ya no se crean). */
    public static final String DIRECT_KIOSK_DISTRIBUTION_DESCRIPTION = "Envío directo a kiosko";
    private static final String DISCOUNT_PERCENT_TAG = "DISCOUNT_PERCENT:";
    private static final String DISCOUNT_AMOUNT_TAG = "DISCOUNT_AMOUNT:";
    private static final String APPLY_HALF_PRICE_TAG = "APPLY_HALF_PRICE:";
    private static final String COLABORADOR_PHONE_TAG = "COLABORADOR_PHONE:";
    private static final String COLABORADOR_TAX_TAG = "COLABORADOR_NIT:";
    private static final int LF_DISPATCH_DEFAULT_LIMIT = 50;
    private static final int LF_DISPATCH_MAX_LIMIT = 200;

    private final ProductDistributionRepository distributionRepository;
    private final ProductShipmentRepository shipmentRepository;
    private final ProductShipmentDetailRepository shipmentDetailRepository;
    private final ProductRepository productRepository;
    private final LocationRepository locationRepository;
    private final ProductInventoryLocationRepository productInventoryLocationRepository;
    private final ProductInventoryKardexRepository productInventoryKardexRepository;
    private final InventoryLocationTypeRepository inventoryLocationTypeRepository;
    private final ProductInventoryService productInventoryService;
    private final KioscoInventoryService kioscoInventoryService;
    private final ProductionOrderRepository productionOrderRepository;
    private final ProductionOrderItemRepository productionOrderItemRepository;
    private final DocumentSeriesRepository documentSeriesRepository;
    private final OpiVendorShipmentNumberService opiVendorShipmentNumberService;
    private final OpvVendorShipmentNumberService opvVendorShipmentNumberService;
    private final ShipmentNumberCounterService shipmentNumberCounterService;
    private final CustomerRepository customerRepository;
    private final UserRepository userRepository;
    private final ColorRepository colorRepository;
    private final ProductCategoryRepository productCategoryRepository;
    private final MaterialRepository materialRepository;
    private final KioscoStockRepository kioscoStockRepository;
    private final KioscoMovementRepository kioscoMovementRepository;
    private final SecurityUtil securityUtil;
    private final KioskSupervisorAssignmentReader kioskSupervisorAssignmentReader;
    private final ProductionOrderWarehouseUnitService productionOrderWarehouseUnitService;
    private final ProductionOrderPartialReleaseRepository partialReleaseRepository;
    private final CustomerAccountService customerAccountService;
    private final ObjectMapper objectMapper;
    private final EmployeeChargeService employeeChargeService;
    private final LfOrderShipmentEditService lfOrderShipmentEditService;

    // ========== DISTRIBUTION ==========

    /**
     * Obtiene todas las distribuciones
     */
    public List<ProductDistributionResponse> getAllDistributions() {
        return getAllDistributions(null);
    }

    /** {@code origin} opcional (MANUAL / REPOSICION); null o vacío devuelve todas, como antes. */
    public List<ProductDistributionResponse> getAllDistributions(String origin) {
        boolean filter = origin != null && !origin.isBlank();
        String wanted = filter ? DistributionOrigin.normalize(origin) : null;
        return distributionRepository.findAll().stream()
                .filter(d -> !filter || wanted.equals(DistributionOrigin.normalize(d.getOrigin())))
                .map(this::toDistributionResponse)
                .collect(Collectors.toList());
    }

    /**
     * Obtiene una distribución por ID
     */
    public ProductDistributionResponse getDistributionById(Long id) throws ResourceNotFoundException {
        ProductDistributionEntity entity = distributionRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("ProductDistribution", id));
        return toDistributionResponse(entity);
    }

    /**
     * Crea una nueva distribución
     */
    public ProductDistributionResponse createDistribution(ProductDistributionRequest request) {
        // Generar número de distribución automáticamente
        String distributionNumber = generateDistributionNumber();
        Long currentUserId = securityUtil.getCurrentUserId();
        
        ProductDistributionEntity entity = ProductDistributionEntity.builder()
                .distributionNumber(distributionNumber)
                .distributionDate(request.getDistributionDate())
                .status(request.getStatus() != null ? request.getStatus() : "DRAFT")
                .description(request.getDescription())
                .origin(DistributionOrigin.MANUAL)
                .createdBy(currentUserId)
                .updatedBy(currentUserId)
                .build();
        
        ProductDistributionEntity saved = distributionRepository.save(entity);
        return toDistributionResponse(saved);
    }

    /**
     * Actualiza una distribución
     */
    public ProductDistributionResponse updateDistribution(Long id, ProductDistributionRequest request) 
            throws ResourceNotFoundException {
        ProductDistributionEntity entity = distributionRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("ProductDistribution", id));
        
        if (request.getDistributionDate() != null) {
            entity.setDistributionDate(request.getDistributionDate());
        }
        if (request.getDescription() != null) {
            entity.setDescription(request.getDescription());
        }
        if (request.getStatus() != null) {
            entity.setStatus(request.getStatus());
        }
        entity.setUpdatedBy(securityUtil.getCurrentUserId());
        
        ProductDistributionEntity saved = distributionRepository.save(entity);
        return toDistributionResponse(saved);
    }

    /**
     * Elimina una distribución (solo si está en DRAFT)
     */
    public void deleteDistribution(Long id) throws ResourceNotFoundException, BusinessException {
        ProductDistributionEntity entity = distributionRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("ProductDistribution", id));
        
        if (!"DRAFT".equals(entity.getStatus())) {
            throw new BusinessException("Solo se pueden eliminar distribuciones en estado DRAFT");
        }
        
        distributionRepository.delete(entity);
    }

    // ========== SHIPMENT ==========

    /**
     * Obtiene todos los envíos de una distribución
     */
    public List<ProductShipmentResponse> getShipmentsByDistribution(Long distributionId) {
        return toShipmentResponses(shipmentRepository.findByDistributionId(distributionId));
    }

    /**
     * Envíos guardados bajo la OP (sin distribución).
     */
    public List<ProductShipmentResponse> getShipmentsByProductionOrder(Long productionOrderId)
            throws ResourceNotFoundException {
        productionOrderRepository.findById(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductionOrder", productionOrderId));
        return toShipmentResponses(shipmentRepository.findByProductionOrderId(productionOrderId));
    }

    /**
     * Vista unificada: envíos de la distribución vinculada (si existe) + envíos directos de la OP.
     */
    public List<ProductShipmentResponse> getShipmentsLinkedToProductionOrder(Long productionOrderId)
            throws ResourceNotFoundException {
        ProductionOrderEntity po = productionOrderRepository.findById(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductionOrder", productionOrderId));
        Map<Long, ProductShipmentResponse> byId = new java.util.LinkedHashMap<>();
        // Solo la OP generada desde una distribución (OPD) trae todos los envíos de la distribución. Una OPK ligada
        // a una distribución (de reposición o la suya) ve solo sus propios envíos, igual que antes.
        if (po.getDistributionId() != null && "DISTRIBUTION".equalsIgnoreCase(safeTrim(po.getOrderType()))) {
            for (ProductShipmentResponse s : getShipmentsByDistribution(po.getDistributionId())) {
                byId.put(s.getId(), s);
            }
        }
        for (ProductShipmentResponse s : getShipmentsByProductionOrder(productionOrderId)) {
            byId.put(s.getId(), s);
        }
        return new java.util.ArrayList<>(byId.values());
    }

    /**
     * Crea o actualiza un envío ligado a una OP INTERNA / CLIENTE_KIOSKO / OPC (cinchos) sin distribución.
     */
    public ProductShipmentResponse createOrUpdateShipmentForProductionOrder(
            Long productionOrderId,
            ProductShipmentRequest request) throws ResourceNotFoundException, BusinessException {
        ProductionOrderEntity order = productionOrderRepository.findById(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductionOrder", productionOrderId));
        assertOrderAllowsDirectShipments(order);
        clearVendorShipmentVoidFlag(order);

        String orderType = order.getOrderType() == null ? "" : order.getOrderType().trim().toUpperCase();
        boolean isInterna = "INTERNA".equals(orderType);
        boolean isCincho = isCinchoOrderType(orderType);
        Long reqLocationId = request.getLocationId();

        if (("CLIENTE_KIOSKO".equals(orderType) || "NORMAL".equals(orderType))
                && reqLocationId == null
                && !isLuisFelipeVendorOrder(order)) {
            throw new BusinessException("CLIENTE_KIOSKO (OPCK) y NORMAL (OPK) requieren kiosko destino.");
        }

        String destinationAddress = resolveDestinationAddress(request, order);
        if (isCincho && reqLocationId == null && destinationAddress.isBlank()) {
            throw new BusinessException("Las órdenes OPC requieren destino/dirección cuando no se indica kiosko.");
        }

        String persistedNotes = isCincho
                ? buildNotesWithDestination(request.getNotes(), destinationAddress)
                : request.getNotes();
        persistedNotes = mergeDocumentDateIntoNotes(persistedNotes, request.getDocumentDate());

        LocationEntity location = null;
        if (reqLocationId != null) {
            location = locationRepository.findById(reqLocationId)
                    .orElseThrow(() -> new ResourceNotFoundException("Location", reqLocationId));
        }
        // OPK a kiosco: el envío vive en la distribución ligada a la OPK (la de reposición que la sugirió, o la
        // suya propia, que se crea con el primer envío). OPCK, LF, OPI y cinchos siguen sin distribución.
        boolean opkKioskShipment = location != null && isKioskReplenishmentOrder(order);
        Long opkDistributionId = opkKioskShipment ? order.getDistributionId() : null;

        List<ProductShipmentRequest.ProductShipmentDetailRequest> normalizedProducts =
                normalizeShipmentProducts(request.getProducts());
        Long partialReleaseId = request.getPartialReleaseId();
        if (partialReleaseId != null && normalizedProducts.isEmpty()) {
            throw new BusinessException("La liberación parcial no tiene productos con cantidad.");
        }
        List<ProductShipmentEntity> allShipmentsForLocation = reqLocationId == null
                ? shipmentRepository.findByProductionOrderIdAndLocationIdIsNullOrderByIdAsc(productionOrderId)
                : shipmentRepository.findByProductionOrderIdAndLocationIdOrderByIdAsc(productionOrderId, reqLocationId);

        ProductShipmentEntity targetShipment = null;
        if (request.getShipmentId() != null) {
            targetShipment = shipmentRepository.findById(request.getShipmentId())
                    .orElseThrow(() -> new ResourceNotFoundException("ProductShipment", request.getShipmentId()));
            if (!productionOrderId.equals(targetShipment.getProductionOrderId())) {
                throw new BusinessException("El envío no pertenece a esta orden de producción.");
            }
            if (targetShipment.getDistributionId() != null
                    && !java.util.Objects.equals(targetShipment.getDistributionId(), opkDistributionId)) {
                throw new BusinessException("Este envío pertenece a una distribución; use el flujo de distribución.");
            }
            if (!java.util.Objects.equals(reqLocationId, targetShipment.getLocationId())) {
                throw new BusinessException("El envío seleccionado no pertenece al destino indicado.");
            }
        }

        if (targetShipment != null) {
            assertShipmentProductsEditable(targetShipment);
            if (!normalizedProducts.isEmpty()) {
                updateShipmentProducts(targetShipment.getId(), normalizedProducts);
            } else {
                shipmentDetailRepository.deleteByShipmentId(targetShipment.getId());
            }
            targetShipment.setNotes(persistedNotes);
            targetShipment.setPackingItems(serializePackingItems(request.getPackingItems()));
            if (request.getShippingCost() != null) {
                targetShipment.setShippingCost(normalizeShippingCost(request.getShippingCost()));
            }
            ProductShipmentEntity saved = shipmentRepository.save(targetShipment);
            return toShipmentResponse(saved);
        }

        List<ProductShipmentEntity> draftShipments = allShipmentsForLocation.stream()
                .filter(s -> "DRAFT".equalsIgnoreCase(s.getStatus()))
                .filter(s -> partialReleaseId == null
                        || java.util.Objects.equals(partialReleaseId, s.getPartialReleaseId()))
                .collect(Collectors.toList());
        for (ProductShipmentEntity draft : draftShipments) {
            shipmentDetailRepository.deleteByShipmentId(draft.getId());
            shipmentRepository.delete(draft);
        }

        if (opkKioskShipment) {
            // La distribución se crea hasta aquí, ya pasadas las validaciones.
            order = ensureOpkDistribution(order);
            opkDistributionId = order.getDistributionId();
            // Si la reposición dejó un envío pendiente de producción para este kiosco, la OPK lo cumple: se reusa
            // (conserva su número) en vez de crear otro envío al mismo kiosco en la misma distribución.
            Optional<ProductShipmentEntity> pending = findPendingProductionShipment(opkDistributionId, reqLocationId);
            if (pending.isPresent()) {
                ProductShipmentEntity reuse = pending.get();
                reuse.setProductionOrderId(productionOrderId);
                reuse.setPartialReleaseId(partialReleaseId);
                reuse.setNotes(persistedNotes);
                reuse.setPackingItems(serializePackingItems(request.getPackingItems()));
                reuse.setShippingCost(normalizeShippingCost(request.getShippingCost()));
                reuse.setUpdatedBy(securityUtil.getCurrentUserId());
                ProductShipmentEntity savedReuse = shipmentRepository.save(reuse);
                if (!normalizedProducts.isEmpty()) {
                    updateShipmentProducts(savedReuse.getId(), normalizedProducts);
                } else {
                    shipmentDetailRepository.deleteByShipmentId(savedReuse.getId());
                }
                return toShipmentResponse(shipmentRepository.findById(savedReuse.getId()).orElse(savedReuse));
            }
        }

        String shipmentNumber;
        if (location != null) {
            shipmentNumber = generateShipmentNumber(location);
        } else if (isLuisFelipeVendorOrder(order) && isCincho) {
            order = ensureLfEnvpOnOrderIfMissing(order);
            shipmentNumber = generateOpcShipmentNumber(order);
        } else if (isLuisFelipeVendorOrder(order)) {
            shipmentNumber = allocateLfEnvpShipmentNumber(order);
        } else if (isCincho || isEntreCuerosCustomerOpv(order)) {
            shipmentNumber = generateOpcShipmentNumber(order);
        } else {
            shipmentNumber = generateShipmentNumberForOpiDocument(order);
        }
        ProductShipmentEntity shipment = ProductShipmentEntity.builder()
                .distributionId(opkDistributionId)
                .productionOrderId(productionOrderId)
                .partialReleaseId(partialReleaseId)
                .shipmentNumber(shipmentNumber)
                .locationId(reqLocationId)
                .status("DRAFT")
                .notes(persistedNotes)
                .packingItems(serializePackingItems(request.getPackingItems()))
                .shippingCost(normalizeShippingCost(request.getShippingCost()))
                .createdBy(securityUtil.getCurrentUserId())
                .updatedBy(securityUtil.getCurrentUserId())
                .build();
        ProductShipmentEntity saved;
        try {
            saved = shipmentRepository.save(shipment);
        } catch (DataIntegrityViolationException ex) {
            String msg = ex.getMessage() == null ? "" : ex.getMessage();
            if (msg.contains("location_id") && reqLocationId == null) {
                throw new BusinessException(
                        "No se puede guardar el envío sin kiosko: falta migración en base de datos. "
                                + "Ejecute: ALTER TABLE product_shipment ALTER COLUMN location_id DROP NOT NULL;");
            }
            throw ex;
        }
        if (!normalizedProducts.isEmpty()) {
            updateShipmentProducts(saved.getId(), normalizedProducts);
        }
        return toShipmentResponse(saved);
    }

    /**
     * Genera envío CONFIRMED desde ítems de la OP (solo tipos cincho / OPC).
     */
    public ProductShipmentResponse generateShipmentFromProductionOrder(
            Long productionOrderId,
            OpcShipmentGenerateRequest request) throws ResourceNotFoundException, BusinessException {
        ProductionOrderEntity order = productionOrderRepository.findById(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductionOrder", productionOrderId));
        if (!isCinchoOrderType(order.getOrderType())) {
            throw new BusinessException("Solo órdenes OPC (CINCHOS, CINCHOS_FOSSILES, CINCHOS_MARCAS) pueden generar envío desde la OP.");
        }
        clearVendorShipmentVoidFlag(order);

        if (isLuisFelipeVendorOrder(order)) {
            assertNoDuplicateLfShipment(productionOrderId, request.getLocationId());
        }

        String destination = request.getDestinationAddress() == null ? "" : request.getDestinationAddress().trim();
        if (destination.isBlank()) {
            destination = resolveLfDefaultDestination(order);
        }
        if (destination.isBlank()) {
            throw new BusinessException("Destino / dirección es obligatorio.");
        }

        List<ProductShipmentRequest.ProductShipmentDetailRequest> products =
                buildShipmentProductsFromOrderItems(productionOrderId, request.getLocationId());
        if (products.isEmpty()) {
            throw new BusinessException("La orden no tiene productos con cantidad para enviar.");
        }

        List<ProductShipmentRequest.PackingItemRequest> packingItems = request.getPackingItems();
        if (packingItems == null || packingItems.isEmpty()) {
            packingItems = parsePackingItemsFromOrderObservations(order);
        }

        ProductShipmentRequest createRequest = ProductShipmentRequest.builder()
                .locationId(request.getLocationId())
                .destinationAddress(destination)
                .notes(request.getNotes())
                .documentDate(request.getDocumentDate())
                .products(products)
                .packingItems(packingItems)
                .shippingCost(request.getShippingCost())
                .build();

        ProductShipmentResponse draft = createOrUpdateShipmentForProductionOrder(productionOrderId, createRequest);
        return confirmShipmentDraft(draft.getId());
    }

    /**
     * Envío CONFIRMED desde liberación parcial (OPC / cinchos LF).
     */
    public ProductShipmentResponse generateShipmentFromPartialRelease(
            Long productionOrderId,
            Long partialReleaseId,
            List<ProductShipmentRequest.ProductShipmentDetailRequest> products,
            OpcShipmentGenerateRequest request) throws ResourceNotFoundException, BusinessException {
        ProductionOrderEntity order = productionOrderRepository.findById(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductionOrder", productionOrderId));
        if (!isCinchoOrderType(order.getOrderType())) {
            throw new BusinessException("El envío rápido desde liberación para cinchos usa solo tipos OPC.");
        }
        if (products == null || products.isEmpty()) {
            throw new BusinessException("La liberación no tiene productos con cantidad.");
        }

        String destination = request.getDestinationAddress() == null ? "" : request.getDestinationAddress().trim();
        if (destination.isBlank()) {
            destination = resolveLfDefaultDestination(order);
        }
        if (destination.isBlank()) {
            throw new BusinessException("Destino / dirección es obligatorio.");
        }

        List<ProductShipmentRequest.PackingItemRequest> packingItems = request.getPackingItems();
        if (packingItems == null) {
            packingItems = List.of();
        }

        ProductShipmentRequest createRequest = ProductShipmentRequest.builder()
                .locationId(request.getLocationId())
                .destinationAddress(destination)
                .notes(request.getNotes())
                .documentDate(request.getDocumentDate())
                .products(products)
                .packingItems(packingItems)
                .partialReleaseId(partialReleaseId)
                .shippingCost(request.getShippingCost())
                .build();

        ProductShipmentResponse draft = createOrUpdateShipmentForProductionOrder(productionOrderId, createRequest);
        return confirmShipmentDraft(draft.getId());
    }

    /**
     * Crea envío DRAFT para liberación parcial (OPV u otros LF sin atajo OPC).
     */
    public ProductShipmentResponse createOrUpdateShipmentForPartialRelease(
            Long productionOrderId,
            Long partialReleaseId,
            ProductShipmentRequest request) throws ResourceNotFoundException, BusinessException {
        if (request == null) {
            request = new ProductShipmentRequest();
        }
        request.setPartialReleaseId(partialReleaseId);
        return createOrUpdateShipmentForProductionOrder(productionOrderId, request);
    }

    /**
     * Pasa un envío de DRAFT a CONFIRMED (listo para enviar / salida de bodega PT).
     */
    public ProductShipmentResponse confirmShipmentDraft(Long shipmentId)
            throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity shipment = shipmentRepository.findById(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductShipment", shipmentId));
        String currentStatus = shipment.getStatus() == null ? "" : shipment.getStatus().trim().toUpperCase();
        if (!"DRAFT".equals(currentStatus)) {
            throw new BusinessException("Solo se puede confirmar un envío en borrador. Estado actual: " + currentStatus);
        }
        List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentId(shipmentId);
        boolean hasPacking = shipment.getPackingItems() != null && !shipment.getPackingItems().trim().isEmpty();
        if (details.isEmpty() && !hasPacking) {
            throw new BusinessException("No se puede confirmar un envío sin productos ni empaques.");
        }
        assertShipmentDetailsHaveCinchoSize(shipmentId);
        // Congela precios en la línea del envío al confirmar (CxC usa este precio, no el catálogo futuro).
        freezeMissingShipmentDetailUnitPrices(shipment, details);
        shipment.setNotes(stripPendingProductionTag(shipment.getNotes()));
        shipment.setStatus("CONFIRMED");
        ProductShipmentEntity saved = shipmentRepository.save(shipment);
        if (saved.getProductionOrderId() != null) {
            // Trazabilidad opcional en Bodega PT: no bloquea confirmación (líneas vienen de OP / parciales).
            productionOrderWarehouseUnitService.markUnitsShippedForProductShipment(
                    saved.getProductionOrderId(),
                    shipmentId,
                    securityUtil.getCurrentUserId());
        }
        return toShipmentResponse(saved);
    }

    /**
     * Envío interno ENVI sin OP: asigna ENVI-nnnnn, descuenta Devoluciones/PT y deja documento en SENT.
     */
    @Transactional(rollbackFor = Exception.class)
    public ProductShipmentResponse dispatchStandaloneInternal(
            String recipientName,
            String recipientPhone,
            String recipientTaxId,
            String notes,
            String documentDate,
            String requestType,
            List<ProductShipmentRequest.ProductShipmentDetailRequest> products)
            throws BusinessException, ResourceNotFoundException {
        return dispatchStandaloneInternal(
                recipientName,
                recipientPhone,
                recipientTaxId,
                notes,
                documentDate,
                requestType,
                null,
                null,
                products);
    }

    @Transactional(rollbackFor = Exception.class)
    public ProductShipmentResponse dispatchStandaloneInternal(
            String recipientName,
            String recipientPhone,
            String recipientTaxId,
            String notes,
            String documentDate,
            String requestType,
            BigDecimal discountPercent,
            BigDecimal discountAmount,
            List<ProductShipmentRequest.ProductShipmentDetailRequest> products)
            throws BusinessException, ResourceNotFoundException {
        return dispatchStandaloneInternal(recipientName, recipientPhone, recipientTaxId, notes, documentDate,
                requestType, discountPercent, discountAmount, products, Map.of());
    }

    /**
     * {@code chosenSources}: bodega elegida por línea (clave {@link #stockSourceKey}). La línea sin elección sale
     * de Devoluciones.
     */
    @Transactional(rollbackFor = Exception.class)
    public ProductShipmentResponse dispatchStandaloneInternal(
            String recipientName,
            String recipientPhone,
            String recipientTaxId,
            String notes,
            String documentDate,
            String requestType,
            BigDecimal discountPercent,
            BigDecimal discountAmount,
            List<ProductShipmentRequest.ProductShipmentDetailRequest> products,
            Map<String, ProductInventoryService.DispatchSource> chosenSources)
            throws BusinessException, ResourceNotFoundException {
        return dispatchStandaloneInternal(recipientName, recipientPhone, recipientTaxId, notes, documentDate,
                requestType, discountPercent, discountAmount, products, chosenSources, null);
    }

    /**
     * {@code reservedShipmentNumber}: ENVI ya apartado (p. ej. el de la OPI de la solicitud al autorizar la
     * producción). Se usa si es ENVI-nnnnn y ningún envío lo tiene; si no, se toma el siguiente del correlativo.
     * Así cada solicitud gasta un solo número y no quedan huecos.
     */
    @Transactional(rollbackFor = Exception.class)
    public ProductShipmentResponse dispatchStandaloneInternal(
            String recipientName,
            String recipientPhone,
            String recipientTaxId,
            String notes,
            String documentDate,
            String requestType,
            BigDecimal discountPercent,
            BigDecimal discountAmount,
            List<ProductShipmentRequest.ProductShipmentDetailRequest> products,
            Map<String, ProductInventoryService.DispatchSource> chosenSources,
            String reservedShipmentNumber)
            throws BusinessException, ResourceNotFoundException {
        String recipient = recipientName == null ? "" : recipientName.trim();
        if (recipient.isBlank()) {
            throw new BusinessException("El nombre de quien recibe es obligatorio.");
        }
        List<ProductShipmentRequest.ProductShipmentDetailRequest> normalizedProducts =
                normalizeShipmentProducts(products);
        if (normalizedProducts.isEmpty()) {
            throw new BusinessException("Debe incluir al menos un producto con cantidad.");
        }
        Map<ProductInventoryService.DispatchSource, List<ProductShipmentRequest.ProductShipmentDetailRequest>>
                bySource = new java.util.LinkedHashMap<>();
        for (ProductShipmentRequest.ProductShipmentDetailRequest line : normalizedProducts) {
            bySource.computeIfAbsent(
                    chosenSources.getOrDefault(
                            stockSourceKey(line.getProductId(), line.getColorId(), line.getSize()),
                            ProductInventoryService.DispatchSource.RETURNS_ONLY),
                    k -> new ArrayList<>()).add(line);
        }
        for (Map.Entry<ProductInventoryService.DispatchSource,
                List<ProductShipmentRequest.ProductShipmentDetailRequest>> group : bySource.entrySet()) {
            assertDispatchStockAvailable(group.getValue(), group.getKey());
        }

        String normalizedRequestType = normalizeInternalRequestType(requestType);
        ResolvedInternalDiscount discount = resolveInternalDiscount(
                normalizedRequestType, discountPercent, discountAmount);
        String shipmentNumber = resolveStandaloneInternalShipmentNumber(reservedShipmentNumber);
        String shipmentNotes = buildStandaloneInternalShipmentNotes(
                recipient,
                recipientPhone,
                recipientTaxId,
                notes,
                documentDate,
                normalizedRequestType,
                discount);
        ProductShipmentEntity shipment = ProductShipmentEntity.builder()
                .distributionId(null)
                .productionOrderId(null)
                .partialReleaseId(null)
                .shipmentNumber(shipmentNumber)
                .locationId(null)
                .status("DRAFT")
                .notes(shipmentNotes)
                .packingItems(null)
                .createdBy(securityUtil.getCurrentUserId())
                .updatedBy(securityUtil.getCurrentUserId())
                .build();
        ProductShipmentEntity saved = shipmentRepository.save(shipment);
        updateShipmentProducts(saved.getId(), normalizedProducts);
        confirmShipmentDraft(saved.getId());
        return sendShipment(saved.getId(), false, chosenSources, Set.of());
    }

    private String resolveStandaloneInternalShipmentNumber(String reservedShipmentNumber) {
        String reserved = safeTrim(reservedShipmentNumber);
        if (!reserved.isEmpty()
                && reserved.matches("(?i)^" + OpiVendorShipmentNumberService.SHIPMENT_PREFIX + "-[0-9]+$")
                && !shipmentRepository.existsByShipmentNumber(reserved)) {
            return reserved.toUpperCase(Locale.ROOT);
        }
        return opiVendorShipmentNumberService.nextNumber();
    }

    /** Clave producto + color + talla con la que se elige la bodega de salida de una línea. */
    String stockSourceKey(Long productId, Long colorId, String size) {
        return productId + "|" + colorId + "|" + normalizeSize(size);
    }

    public void validateDispatchStock(List<ProductShipmentRequest.ProductShipmentDetailRequest> products)
            throws BusinessException, ResourceNotFoundException {
        List<ProductShipmentRequest.ProductShipmentDetailRequest> normalized = normalizeShipmentProducts(products);
        if (normalized.isEmpty()) {
            throw new BusinessException("Debe incluir al menos un producto con cantidad.");
        }
        assertDispatchStockAvailable(normalized);
    }

    public List<DispatchStockShortageResponse> computeDispatchStockShortages(
            List<ProductShipmentRequest.ProductShipmentDetailRequest> products)
            throws BusinessException, ResourceNotFoundException {
        List<ProductShipmentRequest.ProductShipmentDetailRequest> normalized = normalizeShipmentProducts(products);
        if (normalized.isEmpty()) {
            throw new BusinessException("Debe incluir al menos un producto con cantidad.");
        }
        return collectDispatchStockLines(normalized, true, ProductInventoryService.DispatchSource.RETURNS_FIRST);
    }

    /**
     * @deprecated Usar solicitud interna ({@link InternalShipmentRequestService}) y aprobación Contabilidad.
     */
    @Transactional(rollbackFor = Exception.class)
    public ProductShipmentResponse createAndDispatchStandaloneInternalShipment(
            StandaloneInternalShipmentRequest request) throws BusinessException, ResourceNotFoundException {
        String requestType = request.isApplyCollaboratorDiscount() ? "PLANILLA" : "PLANILLA";
        return dispatchStandaloneInternal(
                request.getRecipientName(),
                request.getRecipientPhone(),
                request.getRecipientTaxId(),
                request.getNotes(),
                request.getDocumentDate(),
                requestType,
                request.getProducts());
    }

    public List<ProductShipmentResponse> listStandaloneInternalShipments() {
        return toShipmentResponses(shipmentRepository.findStandaloneInternalEnviShipments());
    }

    /**
     * Envío directo a kiosko sin OP ni distribución (sale solo de Devoluciones al enviarlo).
     * Por defecto solo confirma el documento; el envío a tránsito se hace después con sendShipment.
     */
    @Transactional(rollbackFor = Exception.class)
    public ProductShipmentResponse createStandaloneKioskShipment(StandaloneKioskShipmentRequest request)
            throws BusinessException, ResourceNotFoundException {
        Long locationId = request.getLocationId();
        if (locationId == null) {
            throw new BusinessException("El kiosko destino es obligatorio.");
        }
        LocationEntity location = locationRepository.findById(locationId)
                .orElseThrow(() -> new ResourceNotFoundException("Location", locationId));
        assertKioskLocation(location);

        List<ProductShipmentRequest.ProductShipmentDetailRequest> normalizedProducts =
                normalizeShipmentProducts(request.getProducts());
        List<ProductShipmentRequest.PackingItemRequest> packingItems = request.getPackingItems();
        boolean hasProducts = !normalizedProducts.isEmpty();
        boolean hasPacking = packingItems != null && !packingItems.isEmpty();
        if (!hasProducts && !hasPacking) {
            throw new BusinessException("Debe incluir al menos un producto o empaque SUM- con cantidad.");
        }
        boolean confirmOnly = request.getConfirmOnly() == null || Boolean.TRUE.equals(request.getConfirmOnly());

        String persistedNotes = mergeDocumentDateIntoNotes(request.getNotes(), request.getDocumentDate());
        Long currentUserId = securityUtil.getCurrentUserId();
        // Envío directo: sin distribución (sale de Devoluciones). Si se eligió una distribución existente, el envío
        // vive en ella y deja de ser directo (sale de Bodega PT como el resto de la distribución).
        boolean withoutDistribution = request.getDistributionId() == null;
        Long distributionId = withoutDistribution
                ? null
                : requireOpenDistribution(request.getDistributionId());
        String shipmentNumber = generateShipmentNumber(location);
        ProductShipmentEntity shipment = ProductShipmentEntity.builder()
                .distributionId(distributionId)
                .withoutDistribution(withoutDistribution)
                .productionOrderId(null)
                .partialReleaseId(null)
                .shipmentNumber(shipmentNumber)
                .locationId(locationId)
                .status("DRAFT")
                .notes(persistedNotes)
                .packingItems(serializePackingItems(packingItems))
                .createdBy(currentUserId)
                .updatedBy(currentUserId)
                .build();
        ProductShipmentEntity saved = shipmentRepository.save(shipment);
        if (hasProducts) {
            updateShipmentProducts(saved.getId(), normalizedProducts);
        }
        ProductShipmentResponse confirmed = confirmShipmentDraft(saved.getId());
        if (confirmOnly) {
            return confirmed;
        }
        return sendShipment(saved.getId(), Boolean.TRUE.equals(request.getTakeShortageFromFallback()));
    }

    /**
     * Crea en una sola transacción la distribución de reposición con sus envíos: por kiosco, un envío CONFIRMED con lo
     * que se manda ahora (el inventario sale de bodega al Enviar, como cualquier envío confirmado) y, si hubo
     * faltante, un envío DRAFT pendiente de producción con ese faltante. Si algo falla no se crea nada.
     */
    @Transactional(rollbackFor = Exception.class)
    public ProductDistributionResponse createReplenishmentDistribution(KioskReplenishmentDistributionRequest request)
            throws BusinessException, ResourceNotFoundException {
        if (request == null || request.getKiosks() == null || request.getKiosks().isEmpty()) {
            throw new BusinessException("Debe incluir al menos un kiosco con unidades para enviar.");
        }
        record KioskPlan(LocationEntity location, String notes,
                         List<ProductShipmentRequest.ProductShipmentDetailRequest> send,
                         List<ProductShipmentRequest.ProductShipmentDetailRequest> shortage) {
        }
        Set<Long> seen = new HashSet<>();
        List<KioskPlan> plans = new ArrayList<>();
        for (KioskReplenishmentDistributionRequest.Kiosk kiosk : request.getKiosks()) {
            if (kiosk == null || kiosk.getLocationId() == null) {
                throw new BusinessException("Cada kiosco de la reposición necesita su ubicación.");
            }
            if (!seen.add(kiosk.getLocationId())) {
                throw new BusinessException("Un kiosco viene repetido en la reposición.");
            }
            LocationEntity location = locationRepository.findById(kiosk.getLocationId())
                    .orElseThrow(() -> new ResourceNotFoundException("Location", kiosk.getLocationId()));
            assertKioskLocation(location);
            List<ProductShipmentRequest.ProductShipmentDetailRequest> send = new ArrayList<>();
            List<ProductShipmentRequest.ProductShipmentDetailRequest> shortage = new ArrayList<>();
            for (KioskReplenishmentDistributionRequest.Line line : kiosk.getLines() == null
                    ? List.<KioskReplenishmentDistributionRequest.Line>of() : kiosk.getLines()) {
                if (line == null || line.getProductId() == null) {
                    continue;
                }
                if (positive(line.getQuantity())) {
                    send.add(ProductShipmentRequest.ProductShipmentDetailRequest.builder()
                            .productId(line.getProductId())
                            .colorId(line.getColorId())
                            .size(line.getSize())
                            .hardwareCondition(line.getHardwareCondition())
                            .quantity(line.getQuantity())
                            .suggestedQuantity(line.getSuggestedQuantity())
                            .build());
                }
                if (positive(line.getShortage())) {
                    shortage.add(ProductShipmentRequest.ProductShipmentDetailRequest.builder()
                            .productId(line.getProductId())
                            .colorId(line.getColorId())
                            .size(line.getSize())
                            .hardwareCondition(line.getHardwareCondition())
                            .quantity(line.getShortage())
                            .suggestedQuantity(line.getShortage())
                            .build());
                }
            }
            if (!send.isEmpty() || !shortage.isEmpty()) {
                plans.add(new KioskPlan(location, kiosk.getNotes(), send, shortage));
            }
        }
        if (plans.isEmpty()) {
            throw new BusinessException("Ningún kiosco tiene unidades para enviar ni faltante para producir.");
        }

        Integer window = request.getWindowDays();
        String description = request.getDescription() == null || request.getDescription().isBlank()
                ? "Reposición automática" + (window != null ? " — venta de " + window + " días" : "")
                : request.getDescription().trim();
        Long userId = securityUtil.getCurrentUserId();
        ProductDistributionEntity distribution = distributionRepository.save(ProductDistributionEntity.builder()
                .distributionNumber(generateDistributionNumber())
                .distributionDate(request.getDistributionDate() != null ? request.getDistributionDate() : LocalDate.now())
                .status("IN_PROGRESS")
                .origin(DistributionOrigin.REPOSICION)
                .replenishmentWindowDays(window)
                .description(description)
                .createdBy(userId)
                .updatedBy(userId)
                .build());

        for (KioskPlan plan : plans) {
            String notes = plan.notes() == null || plan.notes().isBlank() ? description : plan.notes().trim();
            if (!plan.send().isEmpty()) {
                ProductShipmentEntity shipment = shipmentRepository.save(ProductShipmentEntity.builder()
                        .distributionId(distribution.getId())
                        .shipmentNumber(generateShipmentNumber(plan.location()))
                        .locationId(plan.location().getId())
                        .status("DRAFT")
                        .notes(notes)
                        .createdBy(userId)
                        .updatedBy(userId)
                        .build());
                updateShipmentProducts(shipment.getId(), plan.send());
                confirmShipmentDraft(shipment.getId());
            }
            if (!plan.shortage().isEmpty()) {
                ProductShipmentEntity pending = shipmentRepository.save(ProductShipmentEntity.builder()
                        .distributionId(distribution.getId())
                        .shipmentNumber(generateShipmentNumber(plan.location()))
                        .locationId(plan.location().getId())
                        .status("DRAFT")
                        .notes(notes + "\n" + PENDING_PRODUCTION_TAG)
                        .createdBy(userId)
                        .updatedBy(userId)
                        .build());
                updateShipmentProducts(pending.getId(), plan.shortage());
            }
        }
        return toDistributionResponse(distributionRepository.findById(distribution.getId()).orElse(distribution));
    }

    private static boolean positive(BigDecimal value) {
        return value != null && value.compareTo(BigDecimal.ZERO) > 0;
    }

    public List<ProductShipmentResponse> listStandaloneKioskShipments() {
        return toShipmentResponses(shipmentRepository.findStandaloneKioskShipments());
    }

    private void assertKioskLocation(LocationEntity location) throws BusinessException {
        String category = location.getCategoria() == null ? "" : location.getCategoria().trim().toUpperCase();
        if (!category.contains("KIOSKO") && !"KIOSK".equals(category)) {
            throw new BusinessException("La ubicación destino debe ser un kiosko.");
        }
    }

    public List<ProductShipmentResponse> listAllInternalEnviShipments() {
        return toShipmentResponses(shipmentRepository.findAllInternalEnviShipments());
    }

    public DispatchStockPreviewResponse previewDispatchStock(Long productId, Long colorId, String size)
            throws BusinessException {
        return previewDispatchStock(productId, colorId, size, false);
    }

    /** {@code internal}: envío interno (OPI) cuenta solo Devoluciones; el resto, Devoluciones + Bodega PT. */
    public DispatchStockPreviewResponse previewDispatchStock(Long productId, Long colorId, String size, boolean internal)
            throws BusinessException {
        return previewDispatchStock(productId, colorId, size, internal, false);
    }

    /**
     * {@code direct}: envío directo a kiosco. El disponible es solo Devoluciones; el desglose muestra también
     * Bodega PT y {@code fallbackAvailableTotal} lo que habría tomando el faltante de PT con autorización.
     */
    public DispatchStockPreviewResponse previewDispatchStock(
            Long productId, Long colorId, String size, boolean internal, boolean direct) throws BusinessException {
        if (productId == null) {
            throw new BusinessException("Producto requerido.");
        }
        String sizeLabel = normalizeSize(size);
        ProductInventoryService.DispatchSource source = internal || direct
                ? ProductInventoryService.DispatchSource.RETURNS_ONLY
                : ProductInventoryService.DispatchSource.RETURNS_FIRST;
        List<LocationEntity> warehouses = productInventoryService.getDispatchSourceWarehouses(direct && !internal
                ? ProductInventoryService.DispatchSource.RETURNS_FIRST
                : source);
        BigDecimal total = productInventoryService.getAvailableQuantityAcrossDispatchWarehouses(
                productId, colorId, sizeLabel, source);
        BigDecimal fallbackTotal = direct && !internal
                ? productInventoryService.getAvailableQuantityAcrossDispatchWarehouses(
                        productId, colorId, sizeLabel, ProductInventoryService.DispatchSource.RETURNS_FIRST)
                : null;
        List<DispatchStockPreviewResponse.DispatchStockBreakdownRow> breakdown = new ArrayList<>();
        for (LocationEntity loc : warehouses) {
            if (loc == null) {
                continue;
            }
            BigDecimal qty = productInventoryService.getAvailableQuantity(
                    productId, loc.getId(), colorId, sizeLabel);
            breakdown.add(DispatchStockPreviewResponse.DispatchStockBreakdownRow.builder()
                    .locationId(loc.getId())
                    .locationCode(loc.getCode())
                    .locationName(loc.getName())
                    .quantity(qty)
                    .build());
        }
        return DispatchStockPreviewResponse.builder()
                .availableTotal(total)
                .breakdown(breakdown)
                .primaryWarehouseLabel(sourceLabel(source))
                .fallbackAvailableTotal(fallbackTotal)
                .build();
    }

    /**
     * Desglose de stock del envío antes de enviarlo (ver {@link ShipmentDispatchStockCheckResponse}). Cuenta lo
     * que falta por salir de cada línea, igual que la validación de {@link #sendShipment(Long, boolean)}.
     */
    @Transactional(readOnly = true)
    public ShipmentDispatchStockCheckResponse checkShipmentDispatchStock(Long shipmentId)
            throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity shipment = shipmentRepository.findById(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Shipment", shipmentId));
        if (!shipmentDispatchesFromPtWarehouses(shipment)) {
            // Envío que no sale de Devoluciones/Bodega PT (reserva de Luis Felipe, documento OPI): no hay
            // faltante que preguntar al despachar.
            return ShipmentDispatchStockCheckResponse.builder()
                    .shipmentId(shipment.getId())
                    .shipmentNumber(shipment.getShipmentNumber())
                    .directKioskShipment(false)
                    .distributionShipment(false)
                    .fallbackAvailable(false)
                    .hasShortage(false)
                    .canSendWithFallback(false)
                    .lines(new ArrayList<>())
                    .build();
        }
        DispatchPlan plan = resolveDispatchPlan(shipment);
        LocationEntity returnsLoc = productInventoryService
                .getDispatchSourceWarehouses(ProductInventoryService.DispatchSource.RETURNS_ONLY).get(0);
        LocationEntity ptLoc = productInventoryService
                .getDispatchSourceWarehouses(ProductInventoryService.DispatchSource.PT_ONLY).get(0);

        List<ShipmentDispatchStockCheckResponse.Line> lines = new ArrayList<>();
        boolean hasShortage = false;
        boolean fallbackCoversAll = true;
        for (ProductShipmentDetailEntity detail : shipmentDetailRepository.findByShipmentId(shipmentId)) {
            BigDecimal qty = detail.getQuantity() != null ? detail.getQuantity() : BigDecimal.ZERO;
            if (qty.compareTo(BigDecimal.ZERO) <= 0
                    || isPackagingProduct(detail.getProductId())
                    || skipsWarehouseForLine(shipment, detail.getProductId())) {
                continue;
            }
            BigDecimal alreadyOut = productInventoryService.getNetConsumedForLine(
                    "SHIPMENT", shipment.getId(), ProductInventoryService.MOVEMENT_SHIPMENT,
                    detail.getProductId(), null, detail.getColorId(), detail.getId());
            BigDecimal needed = qty.subtract(alreadyOut).max(BigDecimal.ZERO);
            BigDecimal returnsQty = productInventoryService.getAvailableQuantity(
                    detail.getProductId(), returnsLoc.getId(), detail.getColorId(), detail.getSizeLabel());
            BigDecimal ptQty = productInventoryService.getAvailableQuantity(
                    detail.getProductId(), ptLoc.getId(), detail.getColorId(), detail.getSizeLabel());
            DispatchPlan linePlan = resolveLineDispatchPlan(shipment, plan, detail.getProductId());
            BigDecimal primaryQty = switch (linePlan.primary()) {
                case RETURNS_ONLY -> returnsQty;
                case PT_ONLY -> ptQty;
                default -> returnsQty.add(ptQty);
            };
            BigDecimal shortage = needed.subtract(primaryQty).max(BigDecimal.ZERO);
            BigDecimal shortageAfterFallback = linePlan.hasFallback()
                    ? needed.subtract(returnsQty.add(ptQty)).max(BigDecimal.ZERO)
                    : shortage;
            hasShortage |= shortage.signum() > 0;
            fallbackCoversAll &= shortageAfterFallback.signum() == 0;

            ProductEntity product = productRepository.findById(detail.getProductId()).orElse(null);
            String colorName = detail.getColorId() == null
                    ? null
                    : colorRepository.findById(detail.getColorId()).map(ColorEntity::getName).orElse(null);
            lines.add(ShipmentDispatchStockCheckResponse.Line.builder()
                    .detailId(detail.getId())
                    .productId(detail.getProductId())
                    .productCode(product != null ? product.getCode() : null)
                    .productName(product != null ? product.getName() : "Producto #" + detail.getProductId())
                    .colorId(detail.getColorId())
                    .colorName(colorName)
                    .size(detail.getSizeLabel())
                    .requiredQuantity(needed)
                    .returnsAvailable(returnsQty)
                    .ptAvailable(ptQty)
                    .primaryAvailable(primaryQty)
                    .fallbackQuantity(!linePlan.hasFallback() ? null
                            : linePlan.fallbackOnly() == ProductInventoryService.DispatchSource.PT_ONLY
                                    ? ptQty : returnsQty)
                    .shortageQuantity(shortage)
                    .shortageAfterFallback(shortageAfterFallback)
                    .build());
        }
        return ShipmentDispatchStockCheckResponse.builder()
                .shipmentId(shipment.getId())
                .shipmentNumber(shipment.getShipmentNumber())
                .directKioskShipment(plan.directKiosk())
                .distributionShipment(plan.distribution())
                .dispatchSource(plan.primary().name())
                .primaryWarehouseLabel(plan.primaryLabel())
                .fallbackWarehouseLabel(plan.fallbackLabel())
                .fallbackAvailable(plan.hasFallback())
                .hasShortage(hasShortage)
                .canSendWithFallback(plan.hasFallback() && hasShortage && fallbackCoversAll)
                .lines(lines)
                .build();
    }

    private void assertDispatchStockAvailable(
            List<ProductShipmentRequest.ProductShipmentDetailRequest> products) throws BusinessException {
        assertDispatchStockAvailable(products, ProductInventoryService.DispatchSource.RETURNS_FIRST);
    }

    private void assertDispatchStockAvailable(
            List<ProductShipmentRequest.ProductShipmentDetailRequest> products,
            ProductInventoryService.DispatchSource source) throws BusinessException {
        List<DispatchStockShortageResponse> shortages = collectDispatchStockLines(products, true, source);
        if (!shortages.isEmpty()) {
            throw new BusinessException(formatDispatchStockShortageMessage(shortages, source));
        }
    }

    /**
     * Disponibilidad por línea (Devoluciones + Bodega PT) para todas las líneas solicitadas,
     * con o sin faltante. {@code shortageQuantity} es 0 cuando alcanza el stock.
     */
    public List<DispatchStockShortageResponse> computeDispatchStockLines(
            List<ProductShipmentRequest.ProductShipmentDetailRequest> products)
            throws BusinessException, ResourceNotFoundException {
        List<ProductShipmentRequest.ProductShipmentDetailRequest> normalized = normalizeShipmentProducts(products);
        if (normalized.isEmpty()) {
            throw new BusinessException("Debe incluir al menos un producto con cantidad.");
        }
        List<DispatchStockShortageResponse> lines =
                collectDispatchStockLines(normalized, false, ProductInventoryService.DispatchSource.RETURNS_FIRST);
        for (DispatchStockShortageResponse line : lines) {
            line.setReturnsAvailable(productInventoryService.getAvailableQuantityAcrossDispatchWarehouses(
                    line.getProductId(), line.getColorId(), line.getSize(),
                    ProductInventoryService.DispatchSource.RETURNS_ONLY));
            line.setPtAvailable(productInventoryService.getAvailableQuantityAcrossDispatchWarehouses(
                    line.getProductId(), line.getColorId(), line.getSize(),
                    ProductInventoryService.DispatchSource.PT_ONLY));
        }
        return lines;
    }

    private List<DispatchStockShortageResponse> collectDispatchStockLines(
            List<ProductShipmentRequest.ProductShipmentDetailRequest> products,
            boolean onlyShortages,
            ProductInventoryService.DispatchSource source) throws BusinessException {
        List<DispatchStockShortageResponse> shortages = new ArrayList<>();
        for (ProductShipmentRequest.ProductShipmentDetailRequest detail : products) {
            BigDecimal stillNeeded = detail.getQuantity() != null ? detail.getQuantity() : BigDecimal.ZERO;
            if (stillNeeded.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            if (isPackagingProduct(detail.getProductId())) {
                continue;
            }
            String sizeLabel = normalizeSize(detail.getSize());
            BigDecimal availableTotal = productInventoryService.getAvailableQuantityAcrossDispatchWarehouses(
                    detail.getProductId(), detail.getColorId(), sizeLabel, source);
            boolean hasShortage = availableTotal.compareTo(stillNeeded) < 0;
            if (hasShortage || !onlyShortages) {
                ProductEntity product = productRepository.findById(detail.getProductId()).orElse(null);
                String productCode = product != null ? product.getCode() : null;
                String productName = product != null ? product.getName() : "Producto";
                BigDecimal shortageQty = hasShortage ? stillNeeded.subtract(availableTotal) : BigDecimal.ZERO;
                shortages.add(DispatchStockShortageResponse.builder()
                        .productId(detail.getProductId())
                        .productCode(productCode)
                        .productName(productName)
                        .colorId(detail.getColorId())
                        .size(sizeLabel)
                        .requiredQuantity(stillNeeded)
                        .availableQuantity(availableTotal)
                        .shortageQuantity(shortageQty)
                        .build());
            }
        }
        return shortages;
    }

    private String formatDispatchStockShortageMessage(List<DispatchStockShortageResponse> shortages)
            throws BusinessException {
        return formatDispatchStockShortageMessage(shortages, ProductInventoryService.DispatchSource.RETURNS_FIRST);
    }

    private String formatDispatchStockShortageMessage(
            List<DispatchStockShortageResponse> shortages,
            ProductInventoryService.DispatchSource source) throws BusinessException {
        boolean returnsOnly = source == ProductInventoryService.DispatchSource.RETURNS_ONLY;
        List<String> lines = new ArrayList<>();
        List<LocationEntity> dispatchWarehouses = productInventoryService.getDispatchSourceWarehouses(source);
        for (DispatchStockShortageResponse shortage : shortages) {
            ProductEntity product = productRepository.findById(shortage.getProductId()).orElse(null);
            String productName = product != null
                    ? product.getCode() + " - " + product.getName()
                    : "Producto";
            String stockBreakdown = buildDispatchStockBreakdown(
                    shortage.getProductId(),
                    shortage.getColorId(),
                    shortage.getSize(),
                    dispatchWarehouses);
            lines.add(productName + ": disponible " + shortage.getAvailableQuantity()
                    + (returnsOnly ? " (Devoluciones: " : " (Devoluciones + Bodega PT: ") + stockBreakdown
                    + "), requerido " + shortage.getRequiredQuantity());
        }
        return (returnsOnly ? "Stock insuficiente en Devoluciones:\n• " : "Stock insuficiente en Devoluciones / Bodega PT:\n• ")
                + String.join("\n• ", lines);
    }

    private String buildStandaloneInternalShipmentNotes(StandaloneInternalShipmentRequest request, String recipient) {
        ResolvedInternalDiscount discount = new ResolvedInternalDiscount(BigDecimal.valueOf(50), null, true);
        return buildStandaloneInternalShipmentNotes(
                recipient,
                request.getRecipientPhone(),
                request.getRecipientTaxId(),
                request.getNotes(),
                request.getDocumentDate(),
                "PLANILLA",
                discount);
    }

    private String buildStandaloneInternalShipmentNotes(
            String recipient,
            String recipientPhone,
            String recipientTaxId,
            String userNotes,
            String documentDate,
            String requestType,
            ResolvedInternalDiscount discount) {
        StringBuilder sb = new StringBuilder();
        String normalizedType = normalizeInternalRequestType(requestType);
        sb.append(INTERNAL_ENVI_TAG).append("\n");
        sb.append(REQUEST_TYPE_TAG).append(normalizedType).append("\n");
        sb.append(DESTINO_PREFIX)
                .append("EXTERNO".equals(normalizedType) ? " Externo — " : " Personal interno — ")
                .append(recipient).append("\n");
        if (recipientPhone != null && !recipientPhone.isBlank()) {
            sb.append(COLABORADOR_PHONE_TAG).append(" ").append(recipientPhone.trim()).append("\n");
        }
        if (recipientTaxId != null && !recipientTaxId.isBlank()) {
            sb.append(COLABORADOR_TAX_TAG).append(" ").append(recipientTaxId.trim()).append("\n");
        }
        if (discount.discountPercent() != null) {
            sb.append(DISCOUNT_PERCENT_TAG)
                    .append(discount.discountPercent().stripTrailingZeros().toPlainString())
                    .append("\n");
        }
        if (discount.discountAmount() != null) {
            sb.append(DISCOUNT_AMOUNT_TAG)
                    .append(discount.discountAmount().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString())
                    .append("\n");
        }
        sb.append(APPLY_HALF_PRICE_TAG).append(discount.legacyHalfPrice() ? "1" : "0").append("\n");
        String merged = mergeDocumentDateIntoNotes(userNotes, documentDate);
        if (merged != null && !merged.isBlank()) {
            if (!sb.isEmpty() && !merged.startsWith("\n")) {
                sb.append("\n");
            }
            sb.append(merged);
        }
        return sb.toString().trim();
    }

    static String normalizeInternalRequestType(String requestType) {
        if (requestType == null || requestType.isBlank()) {
            return "PLANILLA";
        }
        String normalized = requestType.trim().toUpperCase(Locale.ROOT);
        if ("DEFECTOS".equals(normalized)) {
            return "DEFECTOS";
        }
        if ("EXTERNO".equals(normalized)) {
            return "EXTERNO";
        }
        if ("OPI".equals(normalized) || "PRODUCCION_INTERNA".equals(normalized)) {
            return "OPI";
        }
        return "PLANILLA";
    }

    static boolean appliesHalfPriceForRequestType(String requestType) {
        return "PLANILLA".equals(requestType);
    }

    static void validateDefectosDiscount(String requestType, BigDecimal discountPercent, BigDecimal discountAmount)
            throws BusinessException {
        if ("OPI".equals(normalizeInternalRequestType(requestType))) {
            return;
        }
        if (!"DEFECTOS".equals(normalizeInternalRequestType(requestType))) {
            return;
        }
        boolean hasPercent = discountPercent != null && discountPercent.compareTo(BigDecimal.ZERO) > 0;
        boolean hasAmount = discountAmount != null && discountAmount.compareTo(BigDecimal.ZERO) > 0;
        if (hasPercent == hasAmount) {
            throw new BusinessException(
                    "Para defectos indique descuento por porcentaje o por monto fijo unitario (Q), no ambos ni ninguno.");
        }
        if (hasPercent && discountPercent.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new BusinessException("El porcentaje de descuento no puede ser mayor a 100.");
        }
    }

    static ResolvedInternalDiscount resolveInternalDiscount(
            String requestType,
            BigDecimal discountPercent,
            BigDecimal discountAmount) throws BusinessException {
        String normalized = normalizeInternalRequestType(requestType);
        if ("PLANILLA".equals(normalized)) {
            return new ResolvedInternalDiscount(BigDecimal.valueOf(50), null, true);
        }
        if ("EXTERNO".equals(normalized)) {
            return resolveExternalDiscount(discountPercent, discountAmount);
        }
        validateDefectosDiscount(normalized, discountPercent, discountAmount);
        if (discountAmount != null && discountAmount.compareTo(BigDecimal.ZERO) > 0) {
            return new ResolvedInternalDiscount(null, discountAmount.setScale(2, java.math.RoundingMode.HALF_UP), false);
        }
        BigDecimal percent = discountPercent.setScale(2, java.math.RoundingMode.HALF_UP);
        boolean legacyHalf = percent.compareTo(BigDecimal.valueOf(50)) == 0;
        return new ResolvedInternalDiscount(percent, null, legacyHalf);
    }

    /**
     * Persona externa: paga precio de lista salvo que se indique el porcentaje del precio que se cobra o un precio
     * unitario fijo. Sin descuento devuelve porcentaje y monto en null.
     */
    private static ResolvedInternalDiscount resolveExternalDiscount(BigDecimal percent, BigDecimal amount)
            throws BusinessException {
        boolean hasPercent = percent != null && percent.compareTo(BigDecimal.ZERO) > 0
                && percent.compareTo(BigDecimal.valueOf(100)) != 0;
        boolean hasAmount = amount != null && amount.compareTo(BigDecimal.ZERO) > 0;
        if (hasPercent && hasAmount) {
            throw new BusinessException("Indique descuento por porcentaje o precio fijo, no ambos.");
        }
        if (hasPercent && percent.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new BusinessException("El porcentaje no puede ser mayor a 100.");
        }
        if (hasAmount) {
            return new ResolvedInternalDiscount(null, amount.setScale(2, java.math.RoundingMode.HALF_UP), false);
        }
        if (hasPercent) {
            return new ResolvedInternalDiscount(percent.setScale(2, java.math.RoundingMode.HALF_UP), null, false);
        }
        return new ResolvedInternalDiscount(null, null, false);
    }

    record ResolvedInternalDiscount(BigDecimal discountPercent, BigDecimal discountAmount, boolean legacyHalfPrice) {}

    /** Envío directo a un cliente de Luis Felipe, desde stock y sin OP (ver {@link DirectSaleShipmentService}). */
    static boolean isDirectSaleShipment(ProductShipmentEntity shipment) {
        return shipment != null && shipment.getDirectSaleCustomerId() != null && shipment.getProductionOrderId() == null;
    }

    /**
     * Plan del envío directo LF: sale de la bodega que se eligió al crearlo; el faltante, de la otra solo si se
     * autoriza al enviar (o se elige por línea), como en el resto de envíos.
     */
    static DispatchPlan directSalePlan(ProductShipmentEntity shipment) {
        if (DirectSaleShipmentService.SOURCE_RETURNS.equals(shipment.getDirectSaleSource())) {
            return new DispatchPlan(
                    ProductInventoryService.DispatchSource.RETURNS_ONLY,
                    ProductInventoryService.DispatchSource.RETURNS_FIRST,
                    ProductInventoryService.DispatchSource.PT_ONLY,
                    RETURNS_WAREHOUSE_LABEL, PT_WAREHOUSE_LABEL, false, false);
        }
        return new DispatchPlan(
                ProductInventoryService.DispatchSource.PT_ONLY,
                ProductInventoryService.DispatchSource.PT_FIRST,
                ProductInventoryService.DispatchSource.RETURNS_ONLY,
                PT_WAREHOUSE_LABEL, RETURNS_WAREHOUSE_LABEL, false, false);
    }

    static boolean isStandaloneInternalEnviShipment(ProductShipmentEntity shipment) {
        if (shipment == null) {
            return false;
        }
        if (shipment.getProductionOrderId() != null || shipment.getDistributionId() != null
                || isDirectSaleShipment(shipment)) {
            return false;
        }
        String shipmentNumber = shipment.getShipmentNumber() == null ? "" : shipment.getShipmentNumber().trim();
        if (shipmentNumber.toUpperCase(Locale.ROOT).startsWith("ENVI-")) {
            return true;
        }
        String notes = shipment.getNotes() == null ? "" : shipment.getNotes().toLowerCase(Locale.ROOT);
        return notes.contains("internal_envi") || notes.contains("personal interno");
    }

    private void assertOrderAllowsDirectShipments(ProductionOrderEntity order) throws BusinessException {
        String ot = order.getOrderType() == null ? "" : order.getOrderType().trim().toUpperCase();
        if ("INTERNA".equals(ot) && "DRAFT".equalsIgnoreCase(order.getStatus())) {
            throw new BusinessException(
                    "La orden INTERNA (OPI) está en borrador. Contabilidad debe autorizar la producción desde Autorizar envíos internos antes de generar envíos.");
        }
        if (!"INTERNA".equals(ot) && !"CLIENTE_KIOSKO".equals(ot) && !"NORMAL".equals(ot) && !isCinchoOrderType(ot)
                && !isLuisFelipeVendorOrder(order) && !isEntreCuerosCustomerOpv(order)) {
            throw new BusinessException(
                    "Solo órdenes INTERNA (OPI), CLIENTE_KIOSKO (OPCK), NORMAL (OPK), OPC (cinchos), OPV Luis Felipe u OPV Entre Cueros permiten envíos sin distribución.");
        }
    }

    private static boolean isCinchoOrderType(String orderType) {
        if (orderType == null) {
            return false;
        }
        String t = orderType.trim().toUpperCase();
        return "CINCHOS".equals(t) || "CINCHOS_FOSSILES".equals(t) || "CINCHOS_MARCAS".equals(t);
    }

    private String resolveDestinationAddress(ProductShipmentRequest request, ProductionOrderEntity order) {
        if (request.getDestinationAddress() != null && !request.getDestinationAddress().isBlank()) {
            return request.getDestinationAddress().trim();
        }
        String fromNotes = extractDestinationFromNotes(request.getNotes());
        if (!fromNotes.isBlank()) {
            return fromNotes;
        }
        if (order != null && order.getCustomerName() != null && !order.getCustomerName().isBlank()) {
            return order.getCustomerName().trim();
        }
        return "";
    }

    private String buildNotesWithDestination(String baseNotes, String destinationAddress) {
        String dest = destinationAddress == null ? "" : destinationAddress.trim();
        StringBuilder sb = new StringBuilder();
        if (!dest.isBlank()) {
            sb.append(DESTINO_PREFIX).append(" ").append(dest);
        }
        String cleaned = stripDestinationLine(stripDocumentDateLine(baseNotes));
        if (cleaned != null && !cleaned.isBlank()) {
            if (sb.length() > 0) {
                sb.append("\n");
            }
            sb.append(cleaned.trim());
        }
        return sb.toString();
    }

    private String mergeDocumentDateIntoNotes(String notes, String documentDate) {
        String cleaned = stripDocumentDateLine(notes);
        if (documentDate == null || documentDate.isBlank()) {
            return cleaned == null || cleaned.isBlank() ? null : cleaned;
        }
        String date = documentDate.trim();
        if (!date.matches("\\d{4}-\\d{2}-\\d{2}")) {
            return cleaned == null || cleaned.isBlank() ? null : cleaned;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(DOCUMENT_DATE_TAG).append(date);
        if (cleaned != null && !cleaned.isBlank()) {
            sb.append("\n").append(cleaned.trim());
        }
        return sb.toString();
    }

    private String stripDocumentDateLine(String rawNotes) {
        if (rawNotes == null || rawNotes.isBlank()) {
            return "";
        }
        return java.util.Arrays.stream(rawNotes.split("\n"))
                .map(String::trim)
                .filter(line -> !line.isEmpty())
                .filter(line -> !line.toUpperCase(Locale.ROOT).startsWith(DOCUMENT_DATE_TAG))
                .collect(Collectors.joining("\n"));
    }

    private String extractDestinationFromNotes(String rawNotes) {
        if (rawNotes == null || rawNotes.isBlank()) {
            return "";
        }
        for (String line : rawNotes.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.toUpperCase().startsWith(DESTINO_PREFIX)) {
                return trimmed.substring(DESTINO_PREFIX.length()).trim();
            }
        }
        return "";
    }

    private String stripDestinationLine(String rawNotes) {
        if (rawNotes == null || rawNotes.isBlank()) {
            return "";
        }
        return java.util.Arrays.stream(rawNotes.split("\n"))
                .map(String::trim)
                .filter(line -> !line.isEmpty())
                .filter(line -> !line.toUpperCase().startsWith(DESTINO_PREFIX))
                .collect(Collectors.joining("\n"));
    }

    private List<ProductShipmentRequest.ProductShipmentDetailRequest> buildShipmentProductsFromOrderItems(
            Long productionOrderId,
            Long locationId) throws ResourceNotFoundException, BusinessException {
        ProductionOrderEntity order = productionOrderRepository.findById(productionOrderId).orElse(null);
        boolean preferSellerPrice = isLuisFelipeVendorOrder(order);
        LocationEntity dest = locationId != null ? locationRepository.findById(locationId).orElse(null) : null;
        List<ProductionOrderItemEntity> items = productionOrderItemRepository.findByProductionOrderId(productionOrderId);
        List<ProductShipmentRequest.ProductShipmentDetailRequest> lines = new ArrayList<>();
        for (ProductionOrderItemEntity item : items) {
            if (item.getProductId() == null) {
                continue;
            }
            ProductEntity product = productRepository.findById(item.getProductId()).orElse(null);
            boolean addedFromSizes = false;
            if (item.getSizesData() != null && !item.getSizesData().isBlank()) {
                try {
                    Map<String, Integer> sizes = objectMapper.readValue(
                            item.getSizesData(), new TypeReference<Map<String, Integer>>() {});
                    for (Map.Entry<String, Integer> entry : sizes.entrySet()) {
                        int qty = entry.getValue() == null ? 0 : entry.getValue();
                        if (qty <= 0) {
                            continue;
                        }
                        BigDecimal unitPrice = resolveShipmentUnitPriceFromOrderItem(
                                item, entry.getKey(), preferSellerPrice);
                        lines.add(ProductShipmentRequest.ProductShipmentDetailRequest.builder()
                                .productId(item.getProductId())
                                .colorId(item.getColorId())
                                .size(entry.getKey())
                                .hardwareCondition(inferShipmentHardware(dest, product, item, entry.getKey()))
                                .quantity(BigDecimal.valueOf(qty))
                                .unitPrice(unitPrice)
                                .build());
                        addedFromSizes = true;
                    }
                } catch (Exception ex) {
                    String label = product != null && product.getCode() != null
                            ? product.getCode()
                            : ("producto " + item.getProductId());
                    throw new BusinessException(
                            "No se pudieron leer las tallas de " + label + ". El envío no se armó.");
                }
            }
            if (!addedFromSizes && item.getQuantity() != null && item.getQuantity() > 0) {
                if (CinchoProductUtils.isCinchoLineForProduction(product)) {
                    String label = product.getCode() != null ? product.getCode() : ("producto " + product.getId());
                    throw new BusinessException(
                            "El cincho " + label + " no tiene tallas. Indique la cantidad de cada talla antes de armar el envío.");
                }
                BigDecimal unitPrice = resolveShipmentUnitPriceFromOrderItem(item, null, preferSellerPrice);
                lines.add(ProductShipmentRequest.ProductShipmentDetailRequest.builder()
                        .productId(item.getProductId())
                        .colorId(item.getColorId())
                        .size("")
                        .hardwareCondition(inferShipmentHardware(dest, product, item, null))
                        .quantity(BigDecimal.valueOf(item.getQuantity()))
                        .unitPrice(unitPrice)
                        .build());
            }
        }
        return normalizeShipmentProducts(lines);
    }

    private BigDecimal resolveShipmentUnitPriceFromOrderItem(
            ProductionOrderItemEntity item, String sizeLabel, boolean preferSellerPrice) {
        BigDecimal price = ProductionOrderItemPricing.resolveForSize(
                item,
                sizeLabel,
                productId -> resolveProductCatalogUnitPrice(productId, preferSellerPrice));
        return price.compareTo(BigDecimal.ZERO) > 0 ? price : null;
    }

    /**
     * Escribe unit_price en líneas del envío que aún no lo tienen.
     * No pisa precios ya guardados (pueden haberse editado al preparar el envío).
     * Catálogo: precio vendedor solo en flujo Luis Felipe; OPCK/OPK usan precio de venta.
     */
    private void freezeMissingShipmentDetailUnitPrices(
            ProductShipmentEntity shipment,
            List<ProductShipmentDetailEntity> details) {
        if (shipment == null || details == null || details.isEmpty()) {
            return;
        }
        ProductionOrderEntity order = shipment.getProductionOrderId() != null
                ? productionOrderRepository.findById(shipment.getProductionOrderId()).orElse(null)
                : null;
        boolean preferSellerPrice = isLuisFelipeVendorOrder(order);
        List<ProductionOrderItemEntity> orderItems = shipment.getProductionOrderId() != null
                ? productionOrderItemRepository.findByProductionOrderId(shipment.getProductionOrderId())
                : List.of();
        boolean dirty = false;
        for (ProductShipmentDetailEntity detail : details) {
            if (detail == null) {
                continue;
            }
            if (detail.getUnitPrice() != null && detail.getUnitPrice().compareTo(BigDecimal.ZERO) > 0) {
                continue;
            }
            BigDecimal frozen = null;
            ProductionOrderItemEntity matched = null;
            for (ProductionOrderItemEntity item : orderItems) {
                if (item.getProductId() == null || !item.getProductId().equals(detail.getProductId())) {
                    continue;
                }
                if (detail.getColorId() == null && item.getColorId() == null) {
                    matched = item;
                    break;
                }
                if (detail.getColorId() != null && detail.getColorId().equals(item.getColorId())) {
                    matched = item;
                    break;
                }
            }
            if (matched == null) {
                matched = orderItems.stream()
                        .filter(i -> detail.getProductId() != null && detail.getProductId().equals(i.getProductId()))
                        .findFirst()
                        .orElse(null);
            }
            if (matched != null) {
                frozen = resolveShipmentUnitPriceFromOrderItem(
                        matched, detail.getSizeLabel(), preferSellerPrice);
            }
            // Envío directo LF: el empaque (SUM-) se queda sin precio, no se cobra.
            if (frozen == null && shipment.getDirectSaleCustomerId() != null && detail.getProductId() != null
                    && productRepository.findById(detail.getProductId())
                            .map(p -> ProductCinchoType.isPackagingProductCode(p.getCode()))
                            .orElse(false)) {
                continue;
            }
            if (frozen == null && detail.getProductId() != null) {
                BigDecimal catalog = resolveProductCatalogUnitPrice(detail.getProductId(), preferSellerPrice);
                if (catalog.compareTo(BigDecimal.ZERO) > 0) {
                    frozen = CinchoSizePricing.applySurcharge(catalog, detail.getSizeLabel());
                }
            }
            if (frozen != null) {
                detail.setUnitPrice(frozen);
                dirty = true;
            }
        }
        if (dirty) {
            shipmentDetailRepository.saveAll(details);
        }
    }

    private BigDecimal resolveProductCatalogUnitPrice(Long productId, boolean preferSellerPrice) {
        if (productId == null) {
            return BigDecimal.ZERO;
        }
        return productRepository.findById(productId)
                .map(p -> {
                    if (preferSellerPrice
                            && p.getSellerPrice() != null
                            && p.getSellerPrice().compareTo(BigDecimal.ZERO) > 0) {
                        return p.getSellerPrice();
                    }
                    if (p.getSalePrice() != null && p.getSalePrice().compareTo(BigDecimal.ZERO) > 0) {
                        return p.getSalePrice();
                    }
                    if (p.getDiscountedPrice() != null && p.getDiscountedPrice().compareTo(BigDecimal.ZERO) > 0) {
                        return p.getDiscountedPrice();
                    }
                    return BigDecimal.ZERO;
                })
                .orElse(BigDecimal.ZERO);
    }

    private String generateOpcShipmentNumber(ProductionOrderEntity order) throws BusinessException {
        String opCode = order.getCode() == null ? "OPC" : order.getCode().trim().toUpperCase();
        opCode = opCode.replaceAll("[^A-Za-z0-9_-]", "_");
        if (isLuisFelipeVendorOrder(order)) {
            long sequence = shipmentNumberCounterService.nextOpcSequence();
            return String.format("%s-ENV-%05d", opCode, sequence);
        }
        int maxSequence = shipmentRepository.findByProductionOrderId(order.getId()).stream()
                .map(ProductShipmentEntity::getShipmentNumber)
                .mapToInt(this::extractTrailingSequence)
                .max()
                .orElse(0);
        int sequence = maxSequence + 1;
        return String.format("%s-ENV-%05d", opCode, sequence);
    }

    /** Destino mostrado cuando no hay location_id (OPI, OPC o ENVI interno sin OP). */
    private String virtualDestinationForDirectShipment(ProductionOrderEntity po, ProductShipmentEntity shipment) {
        if (po == null && shipment != null && isStandaloneInternalEnviShipment(shipment)) {
            String dest = extractDestinationFromNotes(shipment.getNotes());
            if (!dest.isBlank()) {
                return dest;
            }
            return "Personal interno / colaborador";
        }
        if (po == null) {
            return null;
        }
        String ot = po.getOrderType() == null ? "" : po.getOrderType().trim().toUpperCase();
        if (isCinchoOrderType(ot)) {
            String dest = shipment != null ? extractDestinationFromNotes(shipment.getNotes()) : "";
            if (!dest.isBlank()) {
                return dest;
            }
            if (po.getCustomerName() != null && !po.getCustomerName().isBlank()) {
                return po.getCustomerName().trim();
            }
            return "Destino OPC";
        }
        if (!"INTERNA".equals(ot)) {
            return null;
        }
        String n = po.getCustomerName();
        if (n != null && !n.isBlank()) {
            return "Personal interno — " + n.trim();
        }
        return "Personal interno / colaborador (sin kiosko)";
    }

    /**
     * GET /shipments/{id} para reimpresión: products[] (size, hardwareCondition, unitPrice,
     * brandName derivado), packingItems, notes, shippingCost y shipmentNumber.
     */
    public ProductShipmentResponse getShipmentById(Long id) throws ResourceNotFoundException {
        ProductShipmentEntity entity = shipmentRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("ProductShipment", id));
        return toShipmentResponse(entity);
    }

    /**
     * Busca envíos de cualquier tipo por número (parcial o exacto).
     */
    @Transactional(readOnly = true)
    public List<ProductShipmentResponse> searchShipmentsByNumber(String query, int limit) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            return List.of();
        }
        int max = Math.min(Math.max(limit, 1), 50);
        return toShipmentResponses(shipmentRepository.searchByShipmentNumberContaining(q).stream()
                .limit(max)
                .collect(Collectors.toList()));
    }

    /**
     * Crea o actualiza un envío en una distribución
     */
    public ProductShipmentResponse createOrUpdateShipment(Long distributionId, ProductShipmentRequest request) 
            throws ResourceNotFoundException, BusinessException {
        // Validar que la distribución existe
        ProductDistributionEntity distribution = distributionRepository.findById(distributionId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductDistribution", distributionId));

        if (request.getLocationId() == null) {
            throw new BusinessException("La distribución requiere ubicación destino (kiosko).");
        }

        // Una distribución completada se puede seguir modificando mientras tenga envíos sin despachar.
        boolean distributionCompleted = "COMPLETED".equalsIgnoreCase(String.valueOf(distribution.getStatus()).trim());
        if (distributionCompleted) {
            assertCompletedDistributionEditable(distribution);
        }

        // Validar que el kiosko existe
        LocationEntity location = locationRepository.findById(request.getLocationId())
                .orElseThrow(() -> new ResourceNotFoundException("Location", request.getLocationId()));

        List<ProductShipmentRequest.ProductShipmentDetailRequest> normalizedProducts =
                normalizeShipmentProducts(request.getProducts());
        List<ProductShipmentEntity> allShipmentsForLocation =
                shipmentRepository.findByDistributionIdAndLocationIdOrderByIdAsc(distributionId, request.getLocationId());

        ProductShipmentEntity targetShipment = null;
        if (request.getShipmentId() != null) {
            targetShipment = shipmentRepository.findById(request.getShipmentId())
                    .orElseThrow(() -> new ResourceNotFoundException("ProductShipment", request.getShipmentId()));
            if (!distributionId.equals(targetShipment.getDistributionId())) {
                throw new BusinessException("El envío seleccionado no pertenece a la distribución.");
            }
            if (targetShipment.getProductionOrderId() != null) {
                throw new BusinessException("Este envío está ligado a una orden sin distribución.");
            }
            if (!request.getLocationId().equals(targetShipment.getLocationId())) {
                throw new BusinessException("El envío seleccionado no pertenece al kiosko indicado.");
            }
        }

        if (targetShipment != null) {
            assertShipmentProductsEditable(targetShipment);
            if (distributionCompleted) {
                String targetStatus = String.valueOf(targetShipment.getStatus()).trim().toUpperCase();
                if (!"DRAFT".equals(targetStatus) && !"CONFIRMED".equals(targetStatus)) {
                    throw new BusinessException(
                            "En una distribución completada solo se editan envíos que aún no se han despachado. "
                                    + "Estado del envío: " + targetStatus);
                }
            }
            if (!normalizedProducts.isEmpty()) {
                updateShipmentProducts(targetShipment.getId(), normalizedProducts);
            } else {
                shipmentDetailRepository.deleteByShipmentId(targetShipment.getId());
            }
            targetShipment.setNotes(request.getNotes());
            targetShipment.setPackingItems(serializePackingItems(request.getPackingItems()));
            targetShipment.setUpdatedBy(securityUtil.getCurrentUserId());
            ProductShipmentEntity saved = shipmentRepository.save(targetShipment);
            return toShipmentResponse(saved);
        }

        // Flujo principal: para kiosko sin shipmentId específico, reemplaza envíos DRAFT del kiosko.
        // Los pendientes de producción (faltante de una reposición) y los de OPK no se tocan aquí.
        List<ProductShipmentEntity> draftShipments = allShipmentsForLocation.stream()
                .filter(s -> "DRAFT".equalsIgnoreCase(s.getStatus()))
                .filter(s -> !isPendingProductionShipment(s))
                .filter(s -> s.getProductionOrderId() == null)
                .collect(Collectors.toList());
        for (ProductShipmentEntity draft : draftShipments) {
            shipmentDetailRepository.deleteByShipmentId(draft.getId());
            shipmentRepository.delete(draft);
        }

        String shipmentNumber = generateShipmentNumber(location);
        Long currentUserId = securityUtil.getCurrentUserId();
        ProductShipmentEntity shipment = ProductShipmentEntity.builder()
                .distributionId(distributionId)
                .shipmentNumber(shipmentNumber)
                .locationId(request.getLocationId())
                .status("DRAFT")
                .notes(request.getNotes())
                .packingItems(serializePackingItems(request.getPackingItems()))
                .createdBy(currentUserId)
                .updatedBy(currentUserId)
                .build();
        ProductShipmentEntity saved = shipmentRepository.save(shipment);
        if (!normalizedProducts.isEmpty()) {
            updateShipmentProducts(saved.getId(), normalizedProducts);
        }
        if (distributionCompleted) {
            // La distribución ya se finalizó: el envío nuevo nace confirmado, como los demás.
            return confirmShipmentDraft(saved.getId());
        }
        return toShipmentResponse(saved);
    }

    /**
     * Una distribución COMPLETED no implica que ya se despachó. Se puede modificar mientras tenga al menos
     * un envío sin despachar (DRAFT/CONFIRMED) y no tenga orden de producción generada al finalizar
     * (esa orden suma los productos de los envíos y quedaría desfasada).
     */
    private void assertCompletedDistributionEditable(ProductDistributionEntity distribution)
            throws BusinessException {
        if (DistributionOrigin.REPOSICION.equals(DistributionOrigin.normalize(distribution.getOrigin()))) {
            throw new BusinessException("Las distribuciones de reposición no se modifican: su faltante ya se "
                    + "calculó para la OPK sugerida.");
        }
        Optional<ProductionOrderEntity> order =
                productionOrderRepository.findFirstByDistributionIdOrderByIdAsc(distribution.getId());
        if (order.isPresent()) {
            throw new BusinessException("La distribución ya generó la orden de producción " + order.get().getCode()
                    + "; no se puede modificar sin desfasarla.");
        }
        boolean hasUnsent = shipmentRepository.findByDistributionId(distribution.getId()).stream()
                .map(s -> String.valueOf(s.getStatus()).trim().toUpperCase())
                .anyMatch(st -> "DRAFT".equals(st) || "CONFIRMED".equals(st));
        if (!hasUnsent) {
            throw new BusinessException(
                    "La distribución completada ya no tiene envíos pendientes de despachar; no se puede modificar.");
        }
    }

    /**
     * Actualiza solo empaques (packing_items) del envío, sin tocar productos ni inventario.
     */
    public ProductShipmentResponse updateShipmentPackingItems(
            Long shipmentId,
            List<ProductShipmentRequest.PackingItemRequest> packingItems)
            throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity shipment = shipmentRepository.findById(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductShipment", shipmentId));
        shipment.setPackingItems(serializePackingItems(zeroPackingPricesForLuisFelipe(shipment, packingItems)));
        return toShipmentResponse(shipmentRepository.save(shipment));
    }

    /** OPV/OPC de Luis Felipe: el empaque no se cobra, el envío no debe guardar precio de empaque. */
    private List<ProductShipmentRequest.PackingItemRequest> zeroPackingPricesForLuisFelipe(
            ProductShipmentEntity shipment,
            List<ProductShipmentRequest.PackingItemRequest> packingItems) {
        if (packingItems == null || shipment.getProductionOrderId() == null) {
            return packingItems;
        }
        boolean luisFelipe = productionOrderRepository.findById(shipment.getProductionOrderId())
                .map(this::isLuisFelipeVendorOrder)
                .orElse(false);
        if (!luisFelipe) {
            return packingItems;
        }
        return packingItems.stream()
                .filter(Objects::nonNull)
                .map(item -> ProductShipmentRequest.PackingItemRequest.builder()
                        .materialId(item.getMaterialId())
                        .quantity(item.getQuantity())
                        .unitPrice(BigDecimal.ZERO)
                        .build())
                .collect(Collectors.toList());
    }

    /**
     * Asigna o limpia el costo de envío del documento (Preparar envíos / parciales).
     */
    @Transactional(rollbackFor = Exception.class)
    public ProductShipmentResponse updateShipmentShippingCost(
            Long shipmentId,
            ProductShipmentShippingCostRequest request)
            throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity shipment = shipmentRepository.findById(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductShipment", shipmentId));
        assertShipmentProductsEditable(shipment);
        if (request == null || request.getShippingCost() == null) {
            shipment.setShippingCost(null);
        } else {
            shipment.setShippingCost(normalizeShippingCost(request.getShippingCost()));
        }
        shipment.setUpdatedBy(securityUtil.getCurrentUserId());
        ProductShipmentEntity saved = shipmentRepository.save(shipment);
        customerAccountService.syncShipmentEntries(shipmentId);
        return toShipmentResponse(saved);
    }

    /**
     * Corrige kiosko destino y/o dirección DESTINO: en notas (borrador, confirmado o en tránsito).
     */
    public ProductShipmentResponse updateShipmentDestination(
            Long shipmentId,
            ProductShipmentDestinationRequest request)
            throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity shipment = shipmentRepository.findByIdForUpdate(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductShipment", shipmentId));
        assertShipmentProductsEditable(shipment);
        if (request == null) {
            throw new BusinessException("Indique el destino a actualizar.");
        }

        boolean changed = false;
        if (request.getLocationId() != null) {
            locationRepository.findById(request.getLocationId())
                    .orElseThrow(() -> new ResourceNotFoundException("Location", request.getLocationId()));
            if (!request.getLocationId().equals(shipment.getLocationId())) {
                shipment.setLocationId(request.getLocationId());
                changed = true;
            }
        }

        if (request.getDestinationAddress() != null) {
            String nextNotes = buildNotesWithDestination(shipment.getNotes(), request.getDestinationAddress());
            String currentNotes = shipment.getNotes() == null ? "" : shipment.getNotes();
            String normalizedNext = nextNotes == null ? "" : nextNotes;
            if (!normalizedNext.equals(currentNotes)) {
                shipment.setNotes(normalizedNext.isBlank() ? null : normalizedNext);
                changed = true;
            }
        }

        if (!changed) {
            return toShipmentResponse(shipment);
        }
        shipment.setUpdatedBy(securityUtil.getCurrentUserId());
        return toShipmentResponse(shipmentRepository.save(shipment));
    }

    /**
     * Actualiza el texto libre de observaciones del envío (impresión), conservando metadatos
     * (DESTINO, DOCUMENT_DATE, packing, ENVI interno, etc.).
     */
    public ProductShipmentResponse updateShipmentObservations(
            Long shipmentId,
            ProductShipmentObservationsRequest request)
            throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity shipment = shipmentRepository.findByIdForUpdate(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductShipment", shipmentId));
        if (request == null || request.getObservations() == null) {
            throw new BusinessException("Indique las observaciones a guardar.");
        }
        String nextNotes = mergeUserObservationIntoNotes(shipment.getNotes(), request.getObservations());
        String current = shipment.getNotes() == null ? "" : shipment.getNotes();
        String normalizedNext = nextNotes == null ? "" : nextNotes;
        if (normalizedNext.equals(current)) {
            return toShipmentResponse(shipment);
        }
        shipment.setNotes(normalizedNext.isBlank() ? null : normalizedNext);
        shipment.setUpdatedBy(securityUtil.getCurrentUserId());
        return toShipmentResponse(shipmentRepository.save(shipment));
    }

    /** Conserva líneas de metadatos y reemplaza el texto libre de observación. */
    private String mergeUserObservationIntoNotes(String existingNotes, String observation) {
        List<String> metaLines = new ArrayList<>();
        if (existingNotes != null && !existingNotes.isBlank()) {
            for (String line : existingNotes.split("\n")) {
                String trimmed = line == null ? "" : line.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (isShipmentNotesMetaLine(trimmed)) {
                    metaLines.add(trimmed);
                }
            }
        }
        String obs = observation == null ? "" : observation.trim();
        StringBuilder sb = new StringBuilder();
        for (String meta : metaLines) {
            if (sb.length() > 0) {
                sb.append("\n");
            }
            sb.append(meta);
        }
        if (!obs.isBlank()) {
            if (sb.length() > 0) {
                sb.append("\n");
            }
            sb.append(obs);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static boolean isShipmentNotesMetaLine(String line) {
        String upper = line.toUpperCase(Locale.ROOT);
        if (upper.startsWith(DESTINO_PREFIX) || upper.startsWith(DOCUMENT_DATE_TAG)) {
            return true;
        }
        if (upper.startsWith("__")) {
            return true;
        }
        return upper.startsWith("INTERNAL_ENVI");
    }

    /**
     * PUT /shipments/{id}/products: reemplazo total. Persiste size, hardwareCondition y unitPrice
     * de cada línea (reimpresión). Si el envío ya salió de PT, revierte y reaplica inventario.
     */
    @Transactional(rollbackFor = Exception.class)
    public ProductShipmentResponse updateShipmentProducts(Long shipmentId, List<ProductShipmentRequest.ProductShipmentDetailRequest> products)
            throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity shipment = shipmentRepository.findByIdForUpdate(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductShipment", shipmentId));
        assertShipmentProductsEditable(shipment);

        List<ProductShipmentRequest.ProductShipmentDetailRequest> normalized = normalizeShipmentProducts(products);
        if (normalized.isEmpty()) {
            throw new BusinessException("El envío debe tener al menos un producto con cantidad.");
        }
        for (ProductShipmentRequest.ProductShipmentDetailRequest line : normalized) {
            ProductEntity product = productRepository.findById(line.getProductId()).orElse(null);
            assertCinchoSizePresent(product, line.getSize());
        }

        String status = shipment.getStatus() == null ? "" : shipment.getStatus().trim().toUpperCase();
        boolean dispatchInventory = shipmentDispatchesFromPtWarehouses(shipment);
        boolean sentStatus = "SENT".equals(status);

        // Envío de una OPV/OPC de Luis Felipe: sus piezas salen de la reserva y se cobran con los precios de la
        // orden, así que solo puede llevar productos de la orden y hasta lo que la orden tiene sin enviar.
        List<ProductShipmentDetailEntity> detailsBeforeEdit = shipmentDetailRepository.findByShipmentId(shipmentId);
        boolean quantitiesChanged = lfOrderShipmentEditService.quantitiesChanged(detailsBeforeEdit, normalized);
        Optional<ProductionOrderEntity> lfReserveOrder = shipment.getProductionOrderId() == null
                ? Optional.empty()
                : productionOrderRepository.findById(shipment.getProductionOrderId())
                        .filter(po -> isVendorReserveShipment(shipment, Optional.of(po)));
        if (lfReserveOrder.isPresent() && quantitiesChanged) {
            if (sentStatus) {
                // Al enviarlo sus piezas ya salieron de la reserva, una por una: cambiar cantidades aquí dejaría
                // la reserva y el cargo sin cuadrar con lo que de verdad salió.
                throw new BusinessException("El envío " + shipment.getShipmentNumber()
                        + " ya fue enviado. Para cambiar sus productos regréselo a confirmado («Regresar»), "
                        + "edítelo y envíelo de nuevo.");
            }
            lfOrderShipmentEditService.assertLinesFitOrder(
                    lfReserveOrder.get(), shipment.getPartialReleaseId(), detailsBeforeEdit, normalized);
        }

        DispatchPlan editPlan = null;
        boolean editUsesFallback = false;
        if (sentStatus && dispatchInventory) {
            editPlan = resolveDispatchPlan(shipment);
            // Si al enviarlo se autorizó tomar el faltante de la otra cubeta, la edición conserva esa autorización.
            // Un ENVI interno autorizado con salida de Bodega PT conserva las dos bodegas al editarlo.
            if (isStandaloneInternalEnviShipment(shipment) && productInventoryService.hasOutflowFromWarehouses(
                    "SHIPMENT", shipment.getId(), ProductInventoryService.DispatchSource.PT_ONLY)) {
                editPlan = DispatchPlan.single(ProductInventoryService.DispatchSource.RETURNS_FIRST);
            }
            // Se lee del kardex: una salida de PT de un cincho no es un faltante autorizado.
            editUsesFallback = editPlan.hasFallback() && shipmentUsedAuthorizedFallback(shipment);
            DispatchPlan planForEdit = editPlan;
            boolean fallbackForEdit = editUsesFallback;
            reverseSentShipmentDispatchInventory(shipment);
            if (isDirectSaleShipment(shipment)) {
                // El paso por la bodega de Luis Felipe se rehace con las líneas nuevas al reenviar.
                productInventoryService.reverseDirectSaleThroughReserve(
                        shipment.getId(), shipment.getShipmentNumber());
            }
            try {
                // Cada línea se valida contra su bodega (los cinchos, contra Bodega PT).
                Map<ProductInventoryService.DispatchSource, List<ProductShipmentRequest.ProductShipmentDetailRequest>>
                        bySource = new java.util.LinkedHashMap<>();
                Set<String> wholeFallbackKeys = wholeFallbackLineKeys(shipment);
                for (ProductShipmentRequest.ProductShipmentDetailRequest line : normalized) {
                    if (skipsWarehouseForLine(shipment, line.getProductId())) {
                        continue;
                    }
                    DispatchPlan linePlan = keepWholeFallback(
                            resolveLineDispatchPlan(shipment, planForEdit, line.getProductId()), wholeFallbackKeys,
                            line.getProductId(), line.getColorId(), line.getSize(), line.getQuantity());
                    ProductInventoryService.DispatchSource lineSource = fallbackForEdit && linePlan.hasFallback()
                            ? linePlan.withFallback()
                            : linePlan.primary();
                    bySource.computeIfAbsent(lineSource, k -> new ArrayList<>()).add(line);
                }
                for (Map.Entry<ProductInventoryService.DispatchSource,
                        List<ProductShipmentRequest.ProductShipmentDetailRequest>> group : bySource.entrySet()) {
                    assertDispatchStockAvailable(group.getValue(), group.getKey());
                }
            } catch (BusinessException ex) {
                // La devolución a PT ya se escribió: sin rollback quedaría stock que no existe con el envío aún SENT.
                org.springframework.transaction.interceptor.TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
                throw ex;
            }
        }

        // La cantidad sugerida por la reposición se conserva al editar líneas (sirve para medir los ajustes).
        Map<String, BigDecimal> previousSuggested = new HashMap<>();
        for (ProductShipmentDetailEntity old : shipmentDetailRepository.findByShipmentId(shipmentId)) {
            if (old.getSuggestedQuantity() != null) {
                previousSuggested.put(suggestedKey(old.getProductId(), old.getColorId(), old.getSizeLabel()),
                        old.getSuggestedQuantity());
            }
        }
        shipmentDetailRepository.deleteByShipmentId(shipmentId);
        try {
            for (ProductShipmentRequest.ProductShipmentDetailRequest line : normalized) {
                BigDecimal suggested = line.getSuggestedQuantity() != null
                        ? line.getSuggestedQuantity()
                        : previousSuggested.get(suggestedKey(line.getProductId(), line.getColorId(), line.getSize()));
                ProductShipmentDetailEntity detail = ProductShipmentDetailEntity.builder()
                        .shipmentId(shipmentId)
                        .productId(line.getProductId())
                        .colorId(line.getColorId())
                        .sizeLabel(normalizeSize(line.getSize()))
                        .hardwareCondition(persistShipmentHardware(
                                shipment.getLocationId(),
                                line.getProductId(),
                                line.getHardwareCondition(),
                                line.getSize()))
                        .quantity(line.getQuantity())
                        .unitPrice(line.getUnitPrice())
                        .suggestedQuantity(suggested)
                        .build();
                shipmentDetailRepository.save(detail);
            }
        } catch (DataIntegrityViolationException ex) {
            throw new BusinessException(
                    "No se pudo guardar el envio por una restriccion de base de datos. " +
                    "Verifica que product_shipment_detail use unique (shipment_id, product_id, color_id, size_label) " +
                    "y no el unique antiguo por (shipment_id, product_id).");
        }

        if (sentStatus && dispatchInventory) {
            redispatchShipmentProducts(shipment, editPlan, editUsesFallback);
        }

        if (quantitiesChanged && "CONFIRMED".equals(status) && shipment.getProductionOrderId() != null) {
            // Al confirmar se ligaron piezas de bodega a este envío según sus líneas de entonces. Se vuelven a
            // ligar con las líneas nuevas: si no, al enviar saldrían de la reserva piezas que ya no van (o
            // faltarían las que se agregaron).
            productionOrderWarehouseUnitService.clearUnitsShippedForProductShipment(
                    shipment.getProductionOrderId(), shipmentId);
            productionOrderWarehouseUnitService.markUnitsShippedForProductShipment(
                    shipment.getProductionOrderId(), shipmentId, securityUtil.getCurrentUserId());
            // Las líneas agregadas después de confirmar también quedan con su precio congelado.
            freezeMissingShipmentDetailUnitPrices(shipment, shipmentDetailRepository.findByShipmentId(shipmentId));
        }
        if (lfReserveOrder.isPresent() && quantitiesChanged) {
            lfOrderShipmentEditService.syncReleaseLines(
                    shipment.getPartialReleaseId(), shipment.getProductionOrderId(), normalized);
        }

        shipment.setUpdatedBy(securityUtil.getCurrentUserId());
        shipmentRepository.save(shipment);
        // Si el envío ya está despachado, su cargo sigue lo realmente enviado.
        customerAccountService.syncShipmentEntries(shipmentId);
        return toShipmentResponse(shipment);
    }

    private void assertShipmentProductsEditable(ProductShipmentEntity shipment) throws BusinessException {
        String status = shipment.getStatus() == null ? "" : shipment.getStatus().trim().toUpperCase();
        if (!"DRAFT".equals(status) && !"CONFIRMED".equals(status) && !"SENT".equals(status)) {
            throw new BusinessException(
                    "No se pueden editar productos de un envío en estado " + status
                            + ". Solo borrador, confirmado o en tránsito (enviado).");
        }
    }

    /**
     * Un envío descarga Devoluciones/Bodega PT salvo que sea un documento OPI sin movimiento de
     * inventario. Los envíos a kiosko también descargan: la recepción en el kiosko carga stock allá,
     * así que sin esta salida las unidades se duplicarían entre bodega y kiosko.
     */
    private boolean shipmentDispatchesFromPtWarehouses(ProductShipmentEntity shipment) {
        Long shipmentLocationId = shipment.getLocationId();
        Optional<ProductionOrderEntity> linkedPoOpt = shipment.getProductionOrderId() == null
                ? Optional.empty()
                : productionOrderRepository.findById(shipment.getProductionOrderId());
        boolean standaloneInternalEnvi = isStandaloneInternalEnviShipment(shipment);
        boolean opiDocumentOnly = !standaloneInternalEnvi
                && shipmentLocationId == null
                && linkedPoOpt
                .map(po -> "INTERNA".equalsIgnoreCase(po.getOrderType() == null ? "" : po.getOrderType().trim()))
                .orElse(false);
        if (opiDocumentOnly) {
            return false;
        }
        if (shipmentLocationId != null || isDirectSaleShipment(shipment)) {
            return true;
        }
        if (isVendorReserveShipment(shipment, linkedPoOpt)) {
            return false;
        }
        boolean opcPtOutOnly = linkedPoOpt
                .map(po -> isCinchoOrderType(po.getOrderType())
                        && !extractDestinationFromNotes(shipment.getNotes()).isBlank())
                .orElse(false);
        return opcPtOutOnly || standaloneInternalEnvi;
    }

    /**
     * Cincho con destino Entrecueros (kiosko Entrecueros, o destino "Entrecueros" en las notas de un
     * envío sin kiosko): no pasa por Devoluciones/Bodega PT, así que no valida stock, no sale de
     * bodega ni queda en tránsito.
     */
    private boolean skipsWarehouseForLine(ProductShipmentEntity shipment, Long productId) {
        if (shipment == null || productId == null || !isShipmentDestinationEntrecueros(shipment)) {
            return false;
        }
        ProductEntity product = productRepository.findById(productId).orElse(null);
        return KioscoInventoryInitRules.isCinchoProduct(product)
                || CinchoProductUtils.isCinchoLineForProduction(product);
    }

    private boolean isShipmentDestinationEntrecueros(ProductShipmentEntity shipment) {
        if (shipment.getLocationId() != null) {
            return KioskPosMode.isEntrecueros(locationRepository.findById(shipment.getLocationId()).orElse(null));
        }
        return normalizeEntreCuerosToken(extractDestinationFromNotes(shipment.getNotes())).contains("ENTRECUEROS");
    }

    static final String RETURNS_WAREHOUSE_LABEL = "Devoluciones";
    static final String PT_WAREHOUSE_LABEL = "Bodega PT";
    static final String DIRECT_KIOSK_KARDEX_PREFIX = "Envío directo a kiosco · ";

    /**
     * De dónde sale un envío. {@code primary} es la única bodega que se usa sin preguntar; si hay
     * {@code withFallback}, el faltante puede tomarse de la otra cubeta solo con autorización explícita
     * al enviar ({@code fallbackOnly} es esa otra cubeta sola, para saber si ya se usó).
     */
    record DispatchPlan(
            ProductInventoryService.DispatchSource primary,
            ProductInventoryService.DispatchSource withFallback,
            ProductInventoryService.DispatchSource fallbackOnly,
            String primaryLabel,
            String fallbackLabel,
            boolean directKiosk,
            boolean distribution) {

        static DispatchPlan single(ProductInventoryService.DispatchSource source) {
            return new DispatchPlan(source, null, null, sourceLabel(source), null, false, false);
        }

        /** Envío directo a kiosco: solo Devoluciones; el faltante, de Bodega PT si se autoriza. */
        static DispatchPlan directKioskPlan() {
            return new DispatchPlan(
                    ProductInventoryService.DispatchSource.RETURNS_ONLY,
                    ProductInventoryService.DispatchSource.RETURNS_FIRST,
                    ProductInventoryService.DispatchSource.PT_ONLY,
                    RETURNS_WAREHOUSE_LABEL, PT_WAREHOUSE_LABEL, true, false);
        }

        /** Envío de una distribución: solo Bodega PT; el faltante, de Devoluciones si se autoriza. */
        static DispatchPlan distributionPlan() {
            return new DispatchPlan(
                    ProductInventoryService.DispatchSource.PT_ONLY,
                    ProductInventoryService.DispatchSource.PT_FIRST,
                    ProductInventoryService.DispatchSource.RETURNS_ONLY,
                    PT_WAREHOUSE_LABEL, RETURNS_WAREHOUSE_LABEL, false, true);
        }

        boolean hasFallback() {
            return withFallback != null;
        }
    }

    static String sourceLabel(ProductInventoryService.DispatchSource source) {
        if (source == ProductInventoryService.DispatchSource.RETURNS_ONLY) {
            return RETURNS_WAREHOUSE_LABEL;
        }
        if (source == ProductInventoryService.DispatchSource.PT_ONLY) {
            return PT_WAREHOUSE_LABEL;
        }
        return RETURNS_WAREHOUSE_LABEL + " / " + PT_WAREHOUSE_LABEL;
    }

    /**
     * Distribución MANUAL que antes se creaba sola para envolver un envío directo a kiosco
     * («Envío directo a kiosko · <kiosko>»). Sus envíos se siguen tratando como directos.
     */
    static boolean isLegacyDirectKioskDistribution(ProductDistributionEntity distribution) {
        return distribution != null
                && distribution.getDescription() != null
                && distribution.getDescription().startsWith(DIRECT_KIOSK_DISTRIBUTION_DESCRIPTION);
    }

    /**
     * Envío directo a kiosco: tiene kiosco destino, no tiene OP ni es ENVI interno, y no pertenece a una
     * distribución (o pertenece a una de las MANUAL «Envío directo a kiosko…» de antes).
     * {@code distribution} es la distribución del envío ya cargada (null si no tiene).
     */
    static boolean isDirectKioskShipment(ProductShipmentEntity shipment, ProductDistributionEntity distribution) {
        if (shipment == null || shipment.getProductionOrderId() != null || shipment.getLocationId() == null) {
            return false;
        }
        if (isStandaloneInternalEnviShipment(shipment)) {
            return false;
        }
        return shipment.getDistributionId() == null || isLegacyDirectKioskDistribution(distribution);
    }

    /**
     * Plan de descarga de un envío:
     * <ul>
     *   <li>ENVI interno (OPI): solo Devoluciones.</li>
     *   <li>Envío directo a kiosco: solo Devoluciones; faltante de Bodega PT con autorización.</li>
     *   <li>Con distribución (MANUAL, OPK, reposición): solo Bodega PT; faltante de Devoluciones con autorización.</li>
     *   <li>OP hecha a pedido (interna, kiosko cliente, cinchos): Bodega PT primero (entró a PT al recibirse).</li>
     *   <li>Resto: Devoluciones primero.</li>
     * </ul>
     */
    DispatchPlan resolveDispatchPlan(ProductShipmentEntity shipment) {
        if (isStandaloneInternalEnviShipment(shipment)) {
            return DispatchPlan.single(ProductInventoryService.DispatchSource.RETURNS_ONLY);
        }
        if (shipment == null) {
            return DispatchPlan.single(ProductInventoryService.DispatchSource.RETURNS_FIRST);
        }
        ProductDistributionEntity distribution = shipment.getDistributionId() == null
                ? null
                : distributionRepository.findById(shipment.getDistributionId()).orElse(null);
        if (isDirectKioskShipment(shipment, distribution)) {
            return DispatchPlan.directKioskPlan();
        }
        if (isDirectSaleShipment(shipment)) {
            return directSalePlan(shipment);
        }
        if (shipment.getDistributionId() != null) {
            return DispatchPlan.distributionPlan();
        }
        if (shipment.getProductionOrderId() == null) {
            return DispatchPlan.single(ProductInventoryService.DispatchSource.RETURNS_FIRST);
        }
        return productionOrderRepository.findById(shipment.getProductionOrderId())
                .map(po -> {
                    String type = po.getOrderType() == null ? "" : po.getOrderType().trim().toUpperCase();
                    boolean madeToOrder = "INTERNA".equals(type)
                            || "CLIENTE_KIOSKO".equals(type)
                            || isCinchoOrderType(type);
                    return DispatchPlan.single(madeToOrder
                            ? ProductInventoryService.DispatchSource.PT_FIRST
                            : ProductInventoryService.DispatchSource.RETURNS_FIRST);
                })
                .orElse(DispatchPlan.single(ProductInventoryService.DispatchSource.RETURNS_FIRST));
    }

    /** Bodega de la que sale un envío sin autorización de faltante (ver {@link #resolveDispatchPlan}). */
    ProductInventoryService.DispatchSource resolveDispatchSource(ProductShipmentEntity shipment) {
        return resolveDispatchPlan(shipment).primary();
    }

    /** Cincho para inventario (mismo criterio que {@link #skipsWarehouseForLine}). */
    private static boolean isCinchoDispatchProduct(ProductEntity product) {
        return product != null
                && (KioscoInventoryInitRules.isCinchoProduct(product) || CinchoProductUtils.isCinchoLineForProduction(product));
    }

    /** True si el envío es de una OPL (orden de venta en línea). */
    boolean isOnlineSaleOrderShipment(ProductShipmentEntity shipment) {
        if (shipment == null || shipment.getProductionOrderId() == null) {
            return false;
        }
        return productionOrderRepository.findById(shipment.getProductionOrderId())
                .map(po -> ProductionPlanningConstants.isOnlineSaleOrder(po.getOrderType(), po.getCode()))
                .orElse(false);
    }

    /**
     * Plan de una línea. Los cinchos se guardan en Bodega PT: salen solo de PT, sin tomar faltante de Devoluciones,
     * sea cual sea el envío. Excepciones: el cincho de una OPL (venta en línea) sale de Devoluciones (y de PT solo si
     * Devoluciones no alcanza), y el de un ENVI interno sigue el plan del envío (solo Devoluciones): la pieza de una
     * OPI entra ahí y la solicitud se autoriza contra esa bodega. El resto de líneas sigue el plan del envío.
     */
    DispatchPlan resolveLineDispatchPlan(ProductShipmentEntity shipment, DispatchPlan shipmentPlan, Long productId) {
        ProductEntity product = productId == null ? null : productRepository.findById(productId).orElse(null);
        if (!isCinchoDispatchProduct(product) || isStandaloneInternalEnviShipment(shipment)) {
            return shipmentPlan;
        }
        boolean onlineSale = isOnlineSaleOrderShipment(shipment);
        ProductInventoryService.DispatchSource source = onlineSale
                ? ProductInventoryService.DispatchSource.RETURNS_FIRST
                : ProductInventoryService.DispatchSource.PT_ONLY;
        return new DispatchPlan(source, null, null, sourceLabel(source), null,
                shipmentPlan.directKiosk(), shipmentPlan.distribution());
    }

    /** True si al enviar se autorizó tomar un faltante de la otra cubeta (queda escrito en el kardex). */
    private boolean shipmentUsedAuthorizedFallback(ProductShipmentEntity shipment) {
        return productInventoryKardexRepository.findByReferenceTypeAndReferenceId("SHIPMENT", shipment.getId()).stream()
                .anyMatch(k -> k.getDescription() != null && k.getDescription().contains(" · faltante tomado de "));
    }

    private static final String WHOLE_FALLBACK_KARDEX_MARK = " · todo tomado de ";

    /** Plan de una línea que sale completa de la cubeta de respaldo. */
    private static DispatchPlan wholeFallbackPlan(DispatchPlan plan) {
        return new DispatchPlan(plan.fallbackOnly(), null, null, plan.fallbackLabel(), null,
                plan.directKiosk(), plan.distribution());
    }

    private static String wholeFallbackNote(DispatchPlan wholeFallbackPlan, String authorizedBy) {
        return WHOLE_FALLBACK_KARDEX_MARK + wholeFallbackPlan.primaryLabel() + " (autorizado por " + authorizedBy + ")";
    }

    /** Líneas (producto + color + talla) que al enviar salieron completas de la otra cubeta, según el kardex. */
    private Set<String> wholeFallbackLineKeys(ProductShipmentEntity shipment) {
        return productInventoryKardexRepository.findByReferenceTypeAndReferenceId("SHIPMENT", shipment.getId()).stream()
                .filter(k -> k.getDescription() != null && k.getDescription().contains(WHOLE_FALLBACK_KARDEX_MARK))
                .map(k -> stockSourceKey(k.getProductId(), k.getColorId(), k.getSizeLabel()))
                .collect(java.util.stream.Collectors.toSet());
    }

    /** Al editar, la línea sigue saliendo de la cubeta elegida mientras esa sola alcance. */
    private DispatchPlan keepWholeFallback(DispatchPlan plan, Set<String> wholeFallbackKeys,
            Long productId, Long colorId, String size, BigDecimal quantity) throws BusinessException {
        if (!plan.hasFallback() || quantity == null
                || !wholeFallbackKeys.contains(stockSourceKey(productId, colorId, size))) {
            return plan;
        }
        BigDecimal available = productInventoryService.getAvailableQuantityAcrossDispatchWarehouses(
                productId, colorId, size, plan.fallbackOnly());
        return available != null && available.compareTo(quantity) >= 0 ? wholeFallbackPlan(plan) : plan;
    }

    /**
     * Descarga una línea del envío según su plan. Sin {@code useFallback} sale solo de la bodega principal.
     * Con él, primero se agota la principal y el resto sale de la otra cubeta, con su propia descripción
     * en el kardex que dice quién lo autorizó.
     */
    private void dispatchShipmentLine(
            ProductShipmentEntity shipment,
            ProductShipmentDetailEntity detail,
            BigDecimal qty,
            String description,
            DispatchPlan plan,
            boolean useFallback,
            String authorizedBy) throws BusinessException {
        String baseDescription = plan.directKiosk() ? DIRECT_KIOSK_KARDEX_PREFIX + description : description;
        boolean fallback = useFallback && plan.hasFallback();
        productInventoryService.decrementFromDispatchWarehouses(
                detail.getProductId(),
                detail.getColorId(),
                detail.getSizeLabel(),
                qty,
                "SHIPMENT",
                shipment.getId(),
                shipment.getShipmentNumber(),
                baseDescription,
                ProductInventoryService.MOVEMENT_SHIPMENT,
                detail.getId(),
                !SKIP_DISPATCH_STOCK_CHECK && !fallback,
                plan.primary());
        if (!fallback) {
            return;
        }
        // La principal ya quedó agotada para esta línea: lo que falte sale de la otra cubeta.
        productInventoryService.decrementFromDispatchWarehouses(
                detail.getProductId(),
                detail.getColorId(),
                detail.getSizeLabel(),
                qty,
                "SHIPMENT",
                shipment.getId(),
                shipment.getShipmentNumber(),
                baseDescription + " · faltante tomado de " + plan.fallbackLabel()
                        + " (autorizado por " + authorizedBy + ")",
                ProductInventoryService.MOVEMENT_SHIPMENT,
                detail.getId(),
                !SKIP_DISPATCH_STOCK_CHECK,
                plan.withFallback());
    }

    private String currentUserDisplayName() {
        Long userId = securityUtil.getCurrentUserId();
        if (userId == null) {
            return "usuario desconocido";
        }
        return userRepository.findById(userId)
                .map(this::userDisplayName)
                .filter(name -> name != null && !name.isBlank())
                .orElse("usuario #" + userId);
    }

    /**
     * Envío de una OP de Luis Felipe sin kiosko destino. Esas piezas ya están vendidas: viven en la
     * reserva desde que se reciben y salen de ella al despachar el envío (o al cerrar la recepción en
     * bodega, lo que pase primero), así que el envío no descarga Bodega PT ni Devoluciones.
     */
    private boolean isVendorReserveShipment(ProductShipmentEntity shipment, Optional<ProductionOrderEntity> linkedPoOpt) {
        return shipment.getLocationId() == null
                && linkedPoOpt
                .map(po -> ProductionPlanningConstants.isLuisFelipeReserveOrder(
                        po.getSellerName(), po.getOrderType(), po.getCode()))
                .orElse(false);
    }

    private void reverseSentShipmentDispatchInventory(ProductShipmentEntity shipment) throws BusinessException {
        productInventoryService.clearTransitForShipment(
                shipment.getId(),
                shipment.getShipmentNumber(),
                "Reversión de tránsito del envío " + shipment.getShipmentNumber());
        productInventoryService.reverseDispatchOutflows(
                "SHIPMENT",
                shipment.getId(),
                ProductInventoryService.MOVEMENT_SHIPMENT,
                shipment.getShipmentNumber(),
                "Reversión de salida del envío " + shipment.getShipmentNumber());
    }

    /**
     * Lo que sale de bodega hacia un destino que confirma recepción queda en "En tránsito" hasta
     * que se recibe; sin destino (OPC / ENVI interno) no hay recepción y no pasa por tránsito.
     */
    private void creditShipmentLineInTransit(ProductShipmentEntity shipment, ProductShipmentDetailEntity detail,
            BigDecimal qty, String destinationLabel) throws BusinessException {
        if (shipment.getLocationId() == null) {
            return;
        }
        productInventoryService.creditTransitForLine(
                detail.getProductId(),
                detail.getColorId(),
                detail.getSizeLabel(),
                qty,
                shipment.getId(),
                shipment.getShipmentNumber(),
                "En tránsito hacia " + destinationLabel,
                detail.getId());
    }

    private void redispatchShipmentProducts(ProductShipmentEntity shipment, DispatchPlan plan, boolean useFallback)
            throws BusinessException {
        String destinationLabel = resolveDispatchDestinationLabel(shipment);
        Set<String> wholeFallbackKeys = wholeFallbackLineKeys(shipment);
        String authorizedBy = useFallback || !wholeFallbackKeys.isEmpty() ? currentUserDisplayName() : null;

        // Las líneas se reescribieron en product_shipment_detail: se releen para descargar contra el
        // id de cada línea, que es lo que hace idempotente la salida sin confundir tallas.
        for (ProductShipmentDetailEntity detail : shipmentDetailRepository.findByShipmentId(shipment.getId())) {
            BigDecimal qty = detail.getQuantity() != null ? detail.getQuantity() : BigDecimal.ZERO;
            if (qty.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            if (isPackagingProduct(detail.getProductId()) || skipsWarehouseForLine(shipment, detail.getProductId())) {
                continue;
            }
            DispatchPlan basePlan = resolveLineDispatchPlan(shipment, plan, detail.getProductId());
            DispatchPlan linePlan = keepWholeFallback(basePlan, wholeFallbackKeys,
                    detail.getProductId(), detail.getColorId(), detail.getSizeLabel(), qty);
            String description = "Reenvío tras edición hacia " + destinationLabel
                    + (linePlan != basePlan ? wholeFallbackNote(linePlan, authorizedBy) : "");
            dispatchShipmentLine(shipment, detail, qty, description, linePlan, useFallback, authorizedBy);
            if (isDirectSaleShipment(shipment)) {
                productInventoryService.passDirectSaleLineThroughReserve(
                        shipment.getId(), shipment.getShipmentNumber(), detail.getId(), detail.getProductId(),
                        detail.getColorId(), detail.getSizeLabel(), qty, destinationLabel);
            }
            creditShipmentLineInTransit(shipment, detail, qty, destinationLabel);
        }
    }

    /**
     * Elimina un envío (solo borrador).
     */
    public void deleteShipment(Long id) throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity entity = shipmentRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("ProductShipment", id));
        String status = entity.getStatus() == null ? "" : entity.getStatus().trim().toUpperCase();
        if (!"DRAFT".equals(status)) {
            throw new BusinessException(
                    "Solo se puede eliminar un envío en borrador. Para anular envíos confirmados use la acción de anulación.");
        }
        shipmentDetailRepository.deleteByShipmentId(id);
        shipmentRepository.delete(entity);
    }

    /**
     * Revierte un envío en tránsito (SENT) a confirmado y devuelve el inventario a PT/Devoluciones.
     * No aplica si el kiosko ya recibió el envío (DELIVERED u otros estados finales).
     */
    @Transactional(rollbackFor = Exception.class)
    public ProductShipmentResponse revertSentShipment(Long shipmentId)
            throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity shipment = shipmentRepository.findByIdForUpdate(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductShipment", shipmentId));
        String currentStatus = shipment.getStatus() == null ? "" : shipment.getStatus().trim().toUpperCase();
        if (!"SENT".equals(currentStatus)) {
            throw new BusinessException(
                    "Solo se puede regresar a bodega un envío en tránsito (SENT). Estado actual: " + currentStatus);
        }
        employeeChargeService.assertShipmentCanBeReverted(shipmentId);
        // Lo que ya no salió no se cobra: se anula el cargo del despacho (o se rechaza si ya tiene pagos).
        customerAccountService.voidEntriesForShipment(shipmentId,
                "Despacho revertido del envío " + shipment.getShipmentNumber());

        if (shipmentDispatchesFromPtWarehouses(shipment)) {
            reverseSentShipmentDispatchInventory(shipment);
        }
        if (isDirectSaleShipment(shipment)) {
            productInventoryService.reverseDirectSaleThroughReserve(shipmentId, shipment.getShipmentNumber());
        }
        if (shipment.getLocationId() == null) {
            // Envío de Luis Felipe: lo que salió de la reserva al despachar vuelve a ella.
            productionOrderWarehouseUnitService.restoreReserveForProductShipment(
                    shipment.getProductionOrderId(), shipmentId, shipment.getShipmentNumber());
        }

        shipment.setStatus("CONFIRMED");
        shipment.setSentAt(null);
        shipment.setSentBy(null);
        shipment.setUpdatedBy(securityUtil.getCurrentUserId());
        ProductShipmentEntity saved = shipmentRepository.save(shipment);

        if (saved.getDistributionId() != null) {
            distributionRepository.findById(saved.getDistributionId()).ifPresent(dist -> {
                if ("DISPATCHED".equalsIgnoreCase(String.valueOf(dist.getStatus()))) {
                    dist.setStatus("IN_PROGRESS");
                    distributionRepository.save(dist);
                }
            });
        }

        return toShipmentResponse(saved);
    }

    /**
     * Anula un envío para poder regenerarlo (DRAFT, CONFIRMED o SENT).
     * En SENT revierte primero la salida de Bodega PT/Devoluciones.
     * No aplica a envíos ya recibidos en kiosko (DELIVERED u otros finales).
     */
    @Transactional(rollbackFor = Exception.class)
    public ProductShipmentResponse cancelShipment(Long shipmentId)
            throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity shipment = shipmentRepository.findByIdForUpdate(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductShipment", shipmentId));
        String currentStatus = shipment.getStatus() == null ? "" : shipment.getStatus().trim().toUpperCase();
        if ("CANCELLED".equals(currentStatus)) {
            return toShipmentResponse(shipment);
        }
        if (!"DRAFT".equals(currentStatus)
                && !"CONFIRMED".equals(currentStatus)
                && !"SENT".equals(currentStatus)) {
            throw new BusinessException(
                    "Solo se puede anular un envío en borrador, confirmado o en tránsito (antes de recibir en kiosko). Estado actual: "
                            + currentStatus);
        }
        // Una compra de colaborador ya descontada o cobrada no se anula; si no, su cargo se anula junto con el envío.
        Optional<EmployeeChargeEntity> purchaseCharge = employeeChargeService.lockCancellableChargeForShipment(shipmentId);
        // Un envío anulado no se cobra: se anula el cargo del despacho (o se rechaza si ya tiene pagos).
        customerAccountService.voidEntriesForShipment(shipmentId,
                "Envío anulado " + shipment.getShipmentNumber());

        boolean wasConfirmedOrSent = "CONFIRMED".equals(currentStatus) || "SENT".equals(currentStatus);
        if ("SENT".equals(currentStatus) && shipmentDispatchesFromPtWarehouses(shipment)) {
            reverseSentShipmentDispatchInventory(shipment);
        }
        if ("SENT".equals(currentStatus) && isDirectSaleShipment(shipment)) {
            productInventoryService.reverseDirectSaleThroughReserve(shipmentId, shipment.getShipmentNumber());
        }
        if ("SENT".equals(currentStatus) && shipment.getLocationId() == null) {
            // Envío de Luis Felipe: lo que salió de la reserva al despachar vuelve a ella (antes de soltar las piezas).
            productionOrderWarehouseUnitService.restoreReserveForProductShipment(
                    shipment.getProductionOrderId(), shipmentId, shipment.getShipmentNumber());
        }

        shipment.setStatus("CANCELLED");
        shipment.setSentAt(null);
        shipment.setSentBy(null);
        shipment.setUpdatedBy(securityUtil.getCurrentUserId());
        ProductShipmentEntity saved = shipmentRepository.save(shipment);

        if (wasConfirmedOrSent && saved.getProductionOrderId() != null) {
            productionOrderWarehouseUnitService.clearUnitsShippedForProductShipment(
                    saved.getProductionOrderId(), shipmentId);
        }
        if (saved.getPartialReleaseId() != null) {
            partialReleaseRepository.findById(saved.getPartialReleaseId()).ifPresent(release -> {
                if ("SHIPPED".equalsIgnoreCase(release.getStatus())) {
                    release.setStatus("CONFIRMED");
                    release.setUpdatedBy(securityUtil.getCurrentUserId());
                    partialReleaseRepository.save(release);
                }
            });
        }
        if (saved.getDistributionId() != null) {
            distributionRepository.findById(saved.getDistributionId()).ifPresent(dist -> {
                if ("DISPATCHED".equalsIgnoreCase(String.valueOf(dist.getStatus()))) {
                    dist.setStatus("IN_PROGRESS");
                    distributionRepository.save(dist);
                }
            });
        }
        rotateVendorNumberAfterCancellingShipment(saved);
        purchaseCharge.ifPresent(employeeChargeService::cancelChargeOfCancelledShipment);
        return toShipmentResponse(saved);
    }

    /**
     * Anula el documento de envío OPV/OPI cuando no hay envío activo en product_shipment.
     */
    public ProductionOrderEntity voidVendorShipmentDocument(Long productionOrderId)
            throws ResourceNotFoundException, BusinessException {
        ProductionOrderEntity order = productionOrderRepository.findById(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductionOrder", productionOrderId));
        if (!allowsVoidVendorShipmentDocument(order)) {
            throw new BusinessException(
                    "Solo órdenes OPV (Luis Felipe) u OPI (INTERNA) permiten anular el documento de envío sin fila en sistema.");
        }
        if (hasActiveProductShipmentForOrder(productionOrderId)) {
            throw new BusinessException(
                    "La orden tiene un envío activo. Anule el envío en Preparar envíos o distribución antes de anular el documento.");
        }
        if (order.getVendorShipmentVoidedAt() != null) {
            return order;
        }
        order.setVendorShipmentVoidedAt(LocalDateTime.now());
        order.setVendorShipmentVoidedBy(securityUtil.getCurrentUserId());
        order.setUpdatedBy(securityUtil.getCurrentUserId());
        productionOrderRepository.save(order);
        assignNextVendorShipmentNumber(order);
        return order;
    }

    private void clearVendorShipmentVoidFlag(ProductionOrderEntity order) {
        if (order == null || order.getVendorShipmentVoidedAt() == null) {
            return;
        }
        order.setVendorShipmentVoidedAt(null);
        order.setVendorShipmentVoidedBy(null);
        order.setUpdatedBy(securityUtil.getCurrentUserId());
        productionOrderRepository.save(order);
    }

    private boolean allowsVoidVendorShipmentDocument(ProductionOrderEntity order) {
        if (order == null) {
            return false;
        }
        String orderType = order.getOrderType() == null ? "" : order.getOrderType().trim().toUpperCase();
        if ("INTERNA".equals(orderType)) {
            return true;
        }
        return isLuisFelipeVendorOrder(order) && !isCinchoOrderType(orderType);
    }

    private boolean hasActiveProductShipmentForOrder(Long productionOrderId) {
        if (productionOrderId == null) {
            return false;
        }
        return shipmentRepository.findByProductionOrderId(productionOrderId).stream()
                .anyMatch(s -> {
                    String st = s.getStatus() == null ? "" : s.getStatus().trim().toUpperCase();
                    return !st.isEmpty() && !"DRAFT".equals(st) && !"CANCELLED".equals(st);
                });
    }

    // ========== COMPLETE DISTRIBUTION ==========

    /**
     * Finaliza una distribución y opcionalmente genera una orden de producción con productos agregados.
     * NO modifica inventarios directamente; los movimientos se harán al procesar envíos / orden.
     */
    public ProductDistributionResponse completeDistribution(Long distributionId, boolean generateProductionOrder)
            throws ResourceNotFoundException, BusinessException {
        ProductDistributionEntity distribution = distributionRepository.findById(distributionId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductDistribution", distributionId));
        
        if ("COMPLETED".equals(distribution.getStatus())) {
            throw new BusinessException("La distribución ya está completada");
        }
        
        if (DistributionOrigin.REPOSICION.equals(DistributionOrigin.normalize(distribution.getOrigin()))) {
            throw new BusinessException("La distribución de reposición ya nace con sus envíos confirmados. "
                    + "El faltante se produce con la OPK sugerida desde Órdenes de producción.");
        }

        // Verificar si ya existe una OP vinculada.
        Optional<ProductionOrderEntity> existingOrder =
                productionOrderRepository.findFirstByDistributionIdOrderByIdAsc(distributionId);
        if (existingOrder.isPresent() && generateProductionOrder) {
            throw new BusinessException("Esta distribución ya tiene una orden de producción generada: " + existingOrder.get().getCode());
        }
        
        // Obtener todos los envíos de la distribución
        List<ProductShipmentEntity> shipments = shipmentRepository.findByDistributionId(distributionId);
        
        if (shipments.isEmpty()) {
            throw new BusinessException("No se puede completar una distribución sin envíos");
        }
        for (ProductShipmentEntity shipment : shipments) {
            assertShipmentDetailsHaveCinchoSize(shipment.getId());
        }
        
        if (generateProductionOrder) {
            // Agregar productos de todos los envíos (sumar cantidades por producto+color)
            // Key: "productId:colorId" (colorId puede ser null → "productId:null")
            Map<String, BigDecimal> aggregatedProducts = new HashMap<>();
            Map<String, Long> keyToProductId = new HashMap<>();
            Map<String, Long> keyToColorId = new HashMap<>();
            Map<String, Map<String, Integer>> sizesByKey = new HashMap<>();

            for (ProductShipmentEntity shipment : shipments) {
                List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentId(shipment.getId());
                for (ProductShipmentDetailEntity detail : details) {
                    if (isPackagingProduct(detail.getProductId())) {
                        continue;
                    }
                    String key = detail.getProductId() + ":" + detail.getColorId();
                    aggregatedProducts.merge(key, detail.getQuantity(), BigDecimal::add);
                    keyToProductId.put(key, detail.getProductId());
                    keyToColorId.put(key, detail.getColorId());
                    String size = normalizeSize(detail.getSizeLabel());
                    if (!size.isEmpty() && detail.getQuantity() != null) {
                        sizesByKey.computeIfAbsent(key, ignored -> new LinkedHashMap<>())
                                .merge(size, detail.getQuantity().intValue(), Integer::sum);
                    }
                }
            }

            if (aggregatedProducts.isEmpty()) {
                throw new BusinessException("No se puede completar una distribución sin productos en los envíos");
            }

            // Generar código de orden de producción
            String orderCode = generateProductionOrderCode();

            // Crear la orden de producción vinculada a la distribución
            ProductionOrderEntity productionOrder = ProductionOrderEntity.builder()
                    .code(orderCode)
                    .orderType("DISTRIBUTION")
                    .distributionId(distributionId)
                    .observations("Orden generada automáticamente desde Distribución #" + distribution.getDistributionNumber())
                    .status("PENDING")
                    .build();
            productionOrder = productionOrderRepository.save(productionOrder);

            // Crear items de la orden con los productos agregados (por producto+color)
            for (Map.Entry<String, BigDecimal> entry : aggregatedProducts.entrySet()) {
                String key = entry.getKey();
                Long productId = keyToProductId.get(key);
                Long colorId = keyToColorId.get(key);

                String sizesData = null;
                Map<String, Integer> sizes = sizesByKey.get(key);
                if (sizes != null && !sizes.isEmpty()) {
                    try {
                        sizesData = objectMapper.writeValueAsString(sizes);
                    } catch (Exception ex) {
                        throw new BusinessException("No se pudieron guardar las tallas de la orden de producción.");
                    }
                }
                ProductionOrderItemEntity item = ProductionOrderItemEntity.builder()
                        .productionOrderId(productionOrder.getId())
                        .productId(productId)
                        .colorId(colorId)
                        .quantity(entry.getValue().intValue())
                        .sizesData(sizesData)
                        .observations("Cantidad total de distribución #" + distribution.getDistributionNumber())
                        .build();
                productionOrderItemRepository.save(item);
            }
        }
        
        // Actualizar estado de los envíos: solo los borradores; un envío ya enviado, recibido o cancelado no
        // regresa a confirmado.
        for (ProductShipmentEntity shipment : shipments) {
            if (!"DRAFT".equalsIgnoreCase(safeTrim(shipment.getStatus()))) {
                continue;
            }
            shipment.setStatus("CONFIRMED");
            shipmentRepository.save(shipment);
        }
        
        // Actualizar estado de la distribución
        distribution.setStatus("COMPLETED");
        ProductDistributionEntity saved = distributionRepository.save(distribution);
        
        return toDistributionResponse(saved);
    }
    
    /**
     * Genera automáticamente el código de orden de producción usando DocumentSeries
     */
    private String generateProductionOrderCode() throws BusinessException {
        String documentType = "PRODUCTION_ORDER";
        String series = "PO";
        
        DocumentSeriesEntity seriesEntity = documentSeriesRepository
                .findByDocumentTypeAndSeriesForUpdate(documentType, series)
                .orElseGet(() -> {
                    DocumentSeriesEntity newSeries = DocumentSeriesEntity.builder()
                            .documentType(documentType)
                            .series(series)
                            .currentCorrelative(0L)
                            .status("active")
                            .description("Serie automática para órdenes de producción")
                            .build();
                    return documentSeriesRepository.save(newSeries);
                });
        
        documentSeriesRepository.incrementCorrelative(seriesEntity.getId());
        seriesEntity.setCurrentCorrelative(seriesEntity.getCurrentCorrelative() + 1);
        documentSeriesRepository.save(seriesEntity);
        
        return String.format("%s-%05d", series, seriesEntity.getCurrentCorrelative());
    }

    // ========== PREPARE & SEND SHIPMENTS ===========

    /**
     * Marca un envío como SENT (en tránsito).
     * <p>
     * Los empaques SUM- ({@code packing_items}) no rebajan inventario PT ni materiales al enviar.
     * La salida de materiales SUM- ocurre en entrega de materiales (kardex / consumo BOM).
     * Al recibir el envío en kiosko, los empaques cargan stock kiosco vía {@link #confirmReceipt}.
     */
    public ProductShipmentResponse sendShipment(Long shipmentId) throws ResourceNotFoundException, BusinessException {
        return sendShipment(shipmentId, false);
    }

    /**
     * {@code takeShortageFromFallback}: el usuario autorizó tomar el faltante de la otra cubeta (envío directo:
     * de Bodega PT; envío de distribución: de Devoluciones). Sin esa autorización el envío sale solo de su
     * bodega principal y falla con el desglose si no alcanza.
     */
    public ProductShipmentResponse sendShipment(Long shipmentId, boolean takeShortageFromFallback)
            throws ResourceNotFoundException, BusinessException {
        return sendShipment(shipmentId, takeShortageFromFallback, Map.of(), Set.of());
    }

    /**
     * {@code fromFallbackDetailIds}: líneas que el usuario eligió sacar completas de la otra cubeta (la que
     * normalmente solo cubre el faltante), sin tocar la principal. También queda escrito en el kardex.
     */
    public ProductShipmentResponse sendShipment(
            Long shipmentId, boolean takeShortageFromFallback, List<Long> fromFallbackDetailIds)
            throws ResourceNotFoundException, BusinessException {
        Set<Long> wholeFallback = fromFallbackDetailIds == null
                ? Set.of()
                : fromFallbackDetailIds.stream().filter(Objects::nonNull).collect(java.util.stream.Collectors.toSet());
        return sendShipment(shipmentId, takeShortageFromFallback, Map.of(), wholeFallback);
    }

    private ProductShipmentResponse sendShipment(
            Long shipmentId,
            boolean takeShortageFromFallback,
            Map<String, ProductInventoryService.DispatchSource> chosenSources,
            Set<Long> wholeFallbackDetailIds)
            throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity shipment = shipmentRepository.findByIdForUpdate(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Shipment", shipmentId));
        String currentStatus = shipment.getStatus() == null ? "" : shipment.getStatus().trim().toUpperCase();

        if (TERMINAL_SHIPMENT_STATUSES.contains(currentStatus)) {
            throw new BusinessException("El envío ya fue procesado y no puede prepararse de nuevo. Estado actual: " + currentStatus);
        }

        if (!"CONFIRMED".equals(currentStatus)) {
            throw new BusinessException("El envío debe estar confirmado para poder enviarse. Estado actual: " + currentStatus);
        }
        // Aplica a todo envío, también a los OPI de solo documento: ningún cincho sale sin talla.
        assertShipmentDetailsHaveCinchoSize(shipmentId);

        if (CustomerAccountService.isHistoricalShipment(shipment)) {
            // Envío histórico (orden anterior a Preparar envíos): no tiene productos, destino ni inventario que mover.
            // Solo se marca como despachado, con su fecha original, y entra a cuentas por cobrar.
            shipment.setStatus("SENT");
            shipment.setSentAt(shipment.getCreatedAt() != null ? shipment.getCreatedAt() : LocalDateTime.now());
            shipment.setSentBy(securityUtil.getCurrentUserId());
            shipment.setUpdatedBy(securityUtil.getCurrentUserId());
            ProductShipmentEntity historical = shipmentRepository.save(shipment);
            // Es el documento de toda la orden: si es de Luis Felipe, sus piezas recibidas salen de la reserva.
            productionOrderWarehouseUnitService.releaseReserveForProductShipment(
                    historical.getProductionOrderId(), shipmentId, historical.getShipmentNumber(), true);
            try {
                customerAccountService.createChargeForDispatchedShipment(shipmentId);
            } catch (BusinessException ex) {
                rethrowIfLedgerBrokeTransaction(historical.getShipmentNumber(), ex);
                log.warn("Envío histórico {} sin cargo de cuentas por cobrar: {}", historical.getShipmentNumber(), ex.getMessage());
            }
            return toShipmentResponse(historical);
        }

        Long shipmentLocationId = shipment.getLocationId();
        Optional<ProductionOrderEntity> linkedPoOpt = shipment.getProductionOrderId() == null
                ? Optional.empty()
                : productionOrderRepository.findById(shipment.getProductionOrderId());
        boolean standaloneInternalEnvi = isStandaloneInternalEnviShipment(shipment);
        boolean opiDocumentOnly = !standaloneInternalEnvi
                && shipmentLocationId == null
                && linkedPoOpt
                .map(po -> "INTERNA".equalsIgnoreCase(po.getOrderType() == null ? "" : po.getOrderType().trim()))
                .orElse(false);
        boolean opcPtOutOnly = shipmentLocationId == null
                && linkedPoOpt
                .map(po -> isCinchoOrderType(po.getOrderType())
                        && !extractDestinationFromNotes(shipment.getNotes()).isBlank())
                .orElse(false);
        boolean ptWarehouseOut = opcPtOutOnly || standaloneInternalEnvi || isDirectSaleShipment(shipment);

        if (opiDocumentOnly) {
            shipment.setStatus("SENT");
            shipment.setSentAt(LocalDateTime.now());
            shipment.setSentBy(securityUtil.getCurrentUserId());
            return toShipmentResponse(shipmentRepository.save(shipment));
        }

        boolean vendorReserveShipment = isVendorReserveShipment(shipment, linkedPoOpt);
        if (shipmentLocationId == null && !ptWarehouseOut && !vendorReserveShipment) {
            throw new BusinessException("El envío no tiene destino (kiosko); no se puede registrar salida de PT.");
        }

        List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentId(shipmentId);
        boolean hasPacking = shipment.getPackingItems() != null && !shipment.getPackingItems().trim().isEmpty();
        if (details.isEmpty() && !hasPacking) {
            throw new BusinessException("No se puede enviar un envío sin productos ni empaques.");
        }
        assertShipmentDetailsHaveCinchoSize(shipmentId);
        // Empaques SUM- solos: no hay líneas de producto ni salida de Bodega PT;
        // al recibir en kiosko el material se convierte en producto de stock.
        if (details.isEmpty()) {
            return transitionConfirmedShipmentToSent(shipmentId, shipment);
        }
        if (vendorReserveShipment) {
            // Las piezas ya están vendidas y se entregan con este envío: salen de la reserva ahora, no al cerrar
            // la recepción en bodega (que casi nunca se cierra y dejaba la reserva inflada).
            productionOrderWarehouseUnitService.releaseReserveForProductShipment(
                    shipment.getProductionOrderId(), shipmentId, shipment.getShipmentNumber(), false);
            return transitionConfirmedShipmentToSent(shipmentId, shipment);
        }

        // El envío a kiosko también descarga bodega: su recepción carga stock del kiosko y sin esta
        // salida las mismas unidades quedarían contadas en los dos lados.
        String destinationLabel = resolveDispatchDestinationLabel(shipment);

        DispatchPlan plan = resolveDispatchPlan(shipment);
        boolean useFallback = takeShortageFromFallback && plan.hasFallback();
        if (!SKIP_DISPATCH_STOCK_CHECK) {
            // Pre-validar stock contra la bodega principal (o principal + respaldo si se autorizó).
            ProductInventoryService.DispatchSource sendSource = useFallback ? plan.withFallback() : plan.primary();
            // El desglose muestra las dos cubetas, para que se vea dónde hay.
            List<LocationEntity> dispatchWarehouses = productInventoryService.getDispatchSourceWarehouses(
                    ProductInventoryService.DispatchSource.RETURNS_FIRST);
            List<String> shortages = new java.util.ArrayList<>();
            boolean ptOnlyCinchoShort = false;
            for (ProductShipmentDetailEntity detail : details) {
                BigDecimal qtyToSend = detail.getQuantity() != null ? detail.getQuantity() : BigDecimal.ZERO;
                if (qtyToSend.compareTo(BigDecimal.ZERO) <= 0) continue;
                if (isPackagingProduct(detail.getProductId())) continue;
                if (skipsWarehouseForLine(shipment, detail.getProductId())) continue;

                String sizeLabel = detail.getSizeLabel();
                BigDecimal alreadyOut = productInventoryService.getNetConsumedForLine(
                        "SHIPMENT", shipment.getId(), ProductInventoryService.MOVEMENT_SHIPMENT,
                        detail.getProductId(), null, detail.getColorId(), detail.getId());
                BigDecimal stillNeeded = qtyToSend.subtract(alreadyOut);
                if (stillNeeded.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }

                // Los cinchos tienen su propia bodega (ver resolveLineDispatchPlan).
                ProductInventoryService.DispatchSource chosen =
                        chosenSources.get(stockSourceKey(detail.getProductId(), detail.getColorId(), sizeLabel));
                DispatchPlan linePlan = chosen != null
                        ? DispatchPlan.single(chosen)
                        : resolveLineDispatchPlan(shipment, plan, detail.getProductId());
                boolean wholeFallback = wholeFallbackDetailIds.contains(detail.getId());
                if (wholeFallback) {
                    if (!linePlan.hasFallback()) {
                        ProductEntity product = productRepository.findById(detail.getProductId()).orElse(null);
                        throw new BusinessException(
                                (product != null ? product.getCode() : "Producto #" + detail.getProductId())
                                        + " solo puede salir de " + linePlan.primaryLabel() + ".");
                    }
                    linePlan = wholeFallbackPlan(linePlan);
                }
                ProductInventoryService.DispatchSource lineSource = linePlan == plan
                        ? sendSource
                        : (useFallback && linePlan.hasFallback() ? linePlan.withFallback() : linePlan.primary());
                BigDecimal availableTotal = productInventoryService.getAvailableQuantityAcrossDispatchWarehouses(
                        detail.getProductId(), detail.getColorId(), sizeLabel, lineSource);
                if (availableTotal.compareTo(stillNeeded) < 0) {
                    if (chosen == null && !wholeFallback && linePlan != plan
                            && lineSource == ProductInventoryService.DispatchSource.PT_ONLY) {
                        ptOnlyCinchoShort = true;
                    }
                    ProductEntity product = productRepository.findById(detail.getProductId()).orElse(null);
                    String productName = product != null ? product.getCode() + " - " + product.getName() : "Producto #" + detail.getProductId();
                    String colorName = "";
                    if (detail.getColorId() != null) {
                        ColorEntity color = colorRepository.findById(detail.getColorId()).orElse(null);
                        colorName = color != null ? " (" + color.getName() + ")" : " (Color #" + detail.getColorId() + ")";
                    }
                    String stockBreakdown = buildDispatchStockBreakdown(
                            detail.getProductId(), detail.getColorId(), sizeLabel, dispatchWarehouses);
                    shortages.add(productName + colorName + ": disponible " + availableTotal
                            + " (" + sourceLabel(lineSource) + "; " + stockBreakdown + "), requerido " + stillNeeded);
                }
            }
            if (!shortages.isEmpty()) {
                String header = "Stock insuficiente en " + sourceLabel(sendSource)
                        + (plan.directKiosk() ? " para el envío directo a kiosco" : " para enviar") + ":\n• ";
                String hint = plan.hasFallback() && !useFallback
                        ? "\nSi el faltante está en " + plan.fallbackLabel() + ", envíe con «Tomar el faltante de "
                                + plan.fallbackLabel() + "»."
                        : "";
                if (ptOnlyCinchoShort) {
                    hint += "\nLos cinchos salen solo de Bodega PT (no se toman de Devoluciones).";
                }
                throw new BusinessException(header + String.join("\n• ", shortages) + hint);
            }
        }

        String authorizedBy = useFallback || !wholeFallbackDetailIds.isEmpty() ? currentUserDisplayName() : null;
        for (ProductShipmentDetailEntity detail : details) {
            BigDecimal qtyToSend = detail.getQuantity() != null ? detail.getQuantity() : BigDecimal.ZERO;
            if (qtyToSend.compareTo(BigDecimal.ZERO) <= 0) continue;
            if (isPackagingProduct(detail.getProductId())) continue;
            if (skipsWarehouseForLine(shipment, detail.getProductId())) continue;

            ProductInventoryService.DispatchSource chosen = chosenSources.get(
                    stockSourceKey(detail.getProductId(), detail.getColorId(), detail.getSizeLabel()));
            DispatchPlan linePlan = chosen != null
                    ? DispatchPlan.single(chosen)
                    : resolveLineDispatchPlan(shipment, plan, detail.getProductId());
            String description = isDirectSaleShipment(shipment)
                    ? "Envío directo LF " + shipment.getShipmentNumber() + " a " + destinationLabel
                    : "Salida a envio en transito hacia " + destinationLabel;
            if (wholeFallbackDetailIds.contains(detail.getId()) && linePlan.hasFallback()) {
                linePlan = wholeFallbackPlan(linePlan);
                description += wholeFallbackNote(linePlan, authorizedBy);
            }
            dispatchShipmentLine(shipment, detail, qtyToSend, description, linePlan, useFallback, authorizedBy);
            if (isDirectSaleShipment(shipment)) {
                // Todo lo que vende Luis Felipe pasa por su bodega: lo que salió de PT/Devoluciones entra a ella
                // y sale hacia el cliente.
                productInventoryService.passDirectSaleLineThroughReserve(
                        shipment.getId(), shipment.getShipmentNumber(), detail.getId(), detail.getProductId(),
                        detail.getColorId(), detail.getSizeLabel(), qtyToSend, destinationLabel);
            }
            creditShipmentLineInTransit(shipment, detail, qtyToSend, destinationLabel);
        }

        return transitionConfirmedShipmentToSent(shipmentId, shipment);
    }

    /**
     * Nombre del destino para la descripción del movimiento: kiosko destino si el envío lo tiene,
     * y si no la línea DESTINO de las notas (OPC / ENVI interno).
     */
    private String resolveDispatchDestinationLabel(ProductShipmentEntity shipment) {
        if (shipment.getLocationId() != null) {
            LocationEntity target = locationRepository.findById(shipment.getLocationId()).orElse(null);
            if (target != null && target.getName() != null && !target.getName().isBlank()) {
                return target.getName();
            }
        }
        String fromNotes = extractDestinationFromNotes(shipment.getNotes());
        return fromNotes.isBlank() ? "destino" : fromNotes;
    }

    private ProductShipmentResponse transitionConfirmedShipmentToSent(
            Long shipmentId,
            ProductShipmentEntity shipment) throws BusinessException {
        LocalDateTime sentAt = LocalDateTime.now();
        Long sentBy = securityUtil.getCurrentUserId();
        int claimed = shipmentRepository.markSentIfConfirmed(shipmentId, sentAt, sentBy);
        if (claimed == 0) {
            ProductShipmentEntity reloaded = shipmentRepository.findById(shipmentId).orElse(shipment);
            String reloadedStatus = reloaded.getStatus() == null ? "" : reloaded.getStatus().trim().toUpperCase();
            if ("SENT".equals(reloadedStatus) || TERMINAL_SHIPMENT_STATUSES.contains(reloadedStatus)) {
                return toShipmentResponse(reloaded);
            }
            throw new BusinessException("El envío ya no está confirmado; no se pudo registrar la salida.");
        }
        ProductShipmentEntity saved = shipmentRepository.findById(shipmentId).orElse(shipment);

        if (saved.getDistributionId() != null) {
            markDistributionDispatchedIfAllSent(saved.getDistributionId());
        }

        // El cargo de cuentas por cobrar nace al despachar. Si no corresponde o falla una validación, no se
        // bloquea la salida física: el envío queda visible en cartera como despachado sin cargo.
        try {
            customerAccountService.createChargeForDispatchedShipment(shipmentId);
        } catch (BusinessException ex) {
            rethrowIfLedgerBrokeTransaction(saved.getShipmentNumber(), ex);
            log.warn("Envío {} despachado sin cargo de cuentas por cobrar: {}", saved.getShipmentNumber(), ex.getMessage());
        }

        return toShipmentResponse(saved);
    }

    /**
     * Si la base rechazó el cargo, la transacción ya quedó marcada para deshacerse y el despacho no se va a guardar:
     * se informa el motivo en vez de seguir y terminar en un «error interno» sin explicación.
     */
    private static void rethrowIfLedgerBrokeTransaction(String shipmentNumber, BusinessException ex)
            throws BusinessException {
        if (TransactionAspectSupport.currentTransactionStatus().isRollbackOnly()) {
            throw new BusinessException("No se pudo enviar " + shipmentNumber
                    + ": falló el registro en cuentas por cobrar. " + ex.getMessage());
        }
    }

    private void markDistributionDispatchedIfAllSent(Long distributionId) {
        if (distributionId == null) {
            return;
        }
        List<ProductShipmentEntity> siblings = shipmentRepository.findByDistributionId(distributionId);
        boolean allTerminal = siblings.stream()
                .allMatch(s -> TERMINAL_SHIPMENT_STATUSES.contains(
                        s.getStatus() == null ? "" : s.getStatus().trim().toUpperCase()));
        if (allTerminal) {
            distributionRepository.findById(distributionId).ifPresent(dist -> {
                dist.setStatus("DISPATCHED");
                distributionRepository.save(dist);
            });
        }
    }

    /**
     * Confirma la recepción de un envío en el kiosco e incrementa inventario del kiosco
     */
    public ProductShipmentResponse confirmReceipt(Long shipmentId, ConfirmReceiptRequest body)
            throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity shipment = shipmentRepository.findByIdForUpdate(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Shipment", shipmentId));

        String currentStatus = shipment.getStatus() == null ? "" : shipment.getStatus().trim().toUpperCase();
        if ("DELIVERED".equals(currentStatus)) {
            return toShipmentResponse(shipment);
        }
        if (!"SENT".equals(currentStatus)) {
            throw new BusinessException("El envío debe estar en tránsito para confirmar recepción. Estado actual: " + shipment.getStatus());
        }

        if (shipment.getLocationId() == null) {
            throw new BusinessException(
                    "El envío no tiene kiosko destino (location_id). No se puede cargar inventario de kiosco.");
        }

        assertMayConfirmReceiptForLocation(shipment.getLocationId());

        String receivedNotes = body != null && body.getNotes() != null ? body.getNotes().trim() : null;
        if (receivedNotes != null && receivedNotes.isEmpty()) {
            receivedNotes = null;
        }

        List<ConfirmReceiptRequest.Item> itemReceipts = body != null && body.getItems() != null
                ? body.getItems()
                : null;

        // Incrementar inventario de productos en la ubicación (kiosco)
        List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentId(shipmentId);
        for (ProductShipmentDetailEntity detail : details) {
            BigDecimal sentQty = detail.getQuantity() != null ? detail.getQuantity() : BigDecimal.ZERO;
            BigDecimal qtyReceived = sentQty;
            String lineNotes = null;

            if (itemReceipts != null) {
                for (ConfirmReceiptRequest.Item ir : itemReceipts) {
                    if (ir == null || ir.getDetailId() == null) {
                        continue;
                    }
                    if (java.util.Objects.equals(ir.getDetailId(), detail.getId())) {
                        if (ir.getQuantityReceived() != null) {
                            qtyReceived = ir.getQuantityReceived();
                        }
                        if (ir.getLineNotes() != null) {
                            lineNotes = ir.getLineNotes().trim();
                            if (lineNotes.isEmpty()) {
                                lineNotes = null;
                            }
                        }
                        break;
                    }
                }
            }

            if (qtyReceived.compareTo(BigDecimal.ZERO) < 0) {
                throw new BusinessException("La cantidad recibida no puede ser negativa para el detalle " + detail.getId());
            }
            if (qtyReceived.compareTo(sentQty) > 0) {
                throw new BusinessException("La cantidad recibida no puede superar la enviada para el detalle " + detail.getId());
            }

            detail.setQuantityReceived(qtyReceived);
            detail.setQuantityDifference(sentQty.subtract(qtyReceived));
            detail.setReceivedLineNotes(lineNotes);
            shipmentDetailRepository.save(detail);

            if (qtyReceived.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }

            applyReceiptInventoryForDetail(shipment, detail, qtyReceived, shipmentReceiptLineReference(shipment, detail));
            // Lo recibido sale de tránsito; la diferencia queda en tránsito como pendiente de recepción.
            productInventoryService.debitTransitForLine(
                    detail.getProductId(),
                    detail.getColorId(),
                    detail.getSizeLabel(),
                    qtyReceived,
                    shipment.getId(),
                    shipment.getShipmentNumber(),
                    "Recepción en kiosko del envío " + shipment.getShipmentNumber(),
                    detail.getId());
        }

        applyReceiptPackingItemsToKioskStock(shipment, details);

        shipment.setStatus("DELIVERED");
        shipment.setReceivedAt(LocalDateTime.now());
        shipment.setReceivedBy(securityUtil.getCurrentUserId());
        shipment.setReceivedNotes(receivedNotes);
        shipmentRepository.save(shipment);

        // Verificar si todos los envíos de la distribución están DELIVERED
        if (shipment.getDistributionId() != null) {
            List<ProductShipmentEntity> allShipments = shipmentRepository.findByDistributionId(shipment.getDistributionId());
            boolean allDelivered = allShipments.stream()
                    .allMatch(s -> "DELIVERED".equalsIgnoreCase(safeTrim(s.getStatus())));
            if (allDelivered) {
                ProductDistributionEntity dist = distributionRepository.findById(shipment.getDistributionId()).orElse(null);
                if (dist != null) {
                    dist.setStatus("COMPLETED");
                    distributionRepository.save(dist);
                }
            }
        }

        return toShipmentResponse(shipmentRepository.findById(shipmentId).orElse(shipment));
    }

    /**
     * Resuelve unidades que quedaron pendientes (en tránsito) al confirmar la recepción: se reciben
     * en el kiosko o, solo un administrador, se regresan a Bodega PT.
     */
    public ProductShipmentResponse resolvePendingReceipt(Long shipmentId, PendingShipmentReceiptRequest body)
            throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity shipment = shipmentRepository.findByIdForUpdate(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Shipment", shipmentId));
        String currentStatus = shipment.getStatus() == null ? "" : shipment.getStatus().trim().toUpperCase();
        if (!"DELIVERED".equals(currentStatus)) {
            throw new BusinessException(
                    "Solo se resuelven pendientes de envíos ya recibidos. Estado actual: " + shipment.getStatus());
        }
        if (shipment.getLocationId() == null) {
            throw new BusinessException("El envío no tiene kiosko destino.");
        }
        if (body == null || body.getItems() == null || body.getItems().isEmpty()) {
            throw new BusinessException("Indique las líneas pendientes a resolver.");
        }
        Set<Long> scope = resolveReceiptLocationScope();
        assertMayAccessKioskLocation(shipment.getLocationId(), scope);

        Map<Long, ProductShipmentDetailEntity> detailsById = shipmentDetailRepository.findByShipmentId(shipmentId)
                .stream()
                .collect(Collectors.toMap(ProductShipmentDetailEntity::getId, d -> d));
        String number = shipment.getShipmentNumber();
        boolean anyReturned = false;
        for (PendingShipmentReceiptRequest.Item item : body.getItems()) {
            if (item == null || item.getDetailId() == null) {
                continue;
            }
            ProductShipmentDetailEntity detail = detailsById.get(item.getDetailId());
            if (detail == null) {
                throw new BusinessException("La línea " + item.getDetailId() + " no pertenece al envío " + number);
            }
            BigDecimal qty = item.getQuantity() != null ? item.getQuantity() : BigDecimal.ZERO;
            if (qty.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            if (qty.stripTrailingZeros().scale() > 0) {
                throw new BusinessException("La cantidad pendiente debe ser un número entero.");
            }
            BigDecimal sent = detail.getQuantity() != null ? detail.getQuantity() : BigDecimal.ZERO;
            BigDecimal received = detail.getQuantityReceived() != null ? detail.getQuantityReceived() : sent;
            BigDecimal pending = sent.subtract(received).max(BigDecimal.ZERO);
            if (qty.compareTo(pending) > 0) {
                throw new BusinessException("La línea " + detail.getId() + " solo tiene "
                        + pending.stripTrailingZeros().toPlainString() + " unidades pendientes.");
            }

            String action = item.getAction() == null || item.getAction().isBlank()
                    ? PendingShipmentReceiptRequest.ACTION_RECEIVE
                    : item.getAction().trim().toUpperCase(Locale.ROOT);
            if (PendingShipmentReceiptRequest.ACTION_RECEIVE.equals(action)) {
                // Referencia propia por recepción (#R + recibido previo): no choca con la recepción
                // original de la línea y un reintento con el mismo estado no duplica la entrada.
                String lineRef = shipmentReceiptLineReference(shipment, detail) + "#R" + received.intValue();
                applyReceiptInventoryForDetail(shipment, detail, qty, lineRef);
                productInventoryService.debitTransitForLine(
                        detail.getProductId(), detail.getColorId(), detail.getSizeLabel(), qty,
                        shipment.getId(), number, "Recepción pendiente del envío " + number, detail.getId());
                detail.setQuantityReceived(received.add(qty));
            } else if (PendingShipmentReceiptRequest.ACTION_RETURN_TO_WAREHOUSE.equals(action)) {
                if (scope != null) {
                    throw new BusinessException("Solo un administrador puede regresar pendientes a Bodega PT.");
                }
                if (!skipsWarehouseForLine(shipment, detail.getProductId())) {
                    productInventoryService.returnTransitToBodegaPt(
                            detail.getProductId(), detail.getColorId(), detail.getSizeLabel(), qty,
                            shipment.getId(), number, "Pendiente del envío " + number + " regresa a Bodega PT",
                            detail.getId());
                }
                // Lo que vuelve a bodega deja de estar pendiente y deja de contar como enviado.
                detail.setQuantity(sent.subtract(qty));
                anyReturned = true;
            } else {
                throw new BusinessException("Acción no válida para pendientes: " + item.getAction());
            }
            BigDecimal newSent = detail.getQuantity() != null ? detail.getQuantity() : BigDecimal.ZERO;
            BigDecimal newReceived = detail.getQuantityReceived() != null ? detail.getQuantityReceived() : newSent;
            detail.setQuantityDifference(newSent.subtract(newReceived).max(BigDecimal.ZERO));
            if (item.getLineNotes() != null && !item.getLineNotes().isBlank()) {
                String prev = detail.getReceivedLineNotes();
                String merged = (prev == null || prev.isBlank() ? "" : prev + " | ") + item.getLineNotes().trim();
                detail.setReceivedLineNotes(merged.length() > 500 ? merged.substring(0, 500) : merged);
            }
            shipmentDetailRepository.save(detail);
        }
        if (anyReturned) {
            // El cargo del despacho sigue lo realmente enviado.
            customerAccountService.syncShipmentEntries(shipmentId);
        }
        return toShipmentResponse(shipmentRepository.findById(shipmentId).orElse(shipment));
    }

    /**
     * Repara inventario de kiosko para un envío DELIVERED: carga todas las líneas del documento
     * (productos, tallas y empaques SUM-) que aún no estén registradas en stock kiosco.
     */
    @Transactional(rollbackFor = Exception.class)
    public ShipmentReceiptRepairResponse repairDeliveredShipmentReceiptInventory(Long shipmentId, boolean force)
            throws ResourceNotFoundException, BusinessException {
        if (force) {
            KioscoShipmentReconcileResponse reconciled = reconcileShipmentReceiptInventory(null, shipmentId);
            return ShipmentReceiptRepairResponse.builder()
                    .repairedLines(reconciled.getLinesReconciled())
                    .warnings(reconciled.getWarnings())
                    .build();
        }
        return repairDeliveredShipmentReceiptInventoryAdditive(shipmentId);
    }

    @Transactional(rollbackFor = Exception.class)
    public ShipmentReceiptRepairResponse repairDeliveredShipmentReceiptInventoryAdditive(Long shipmentId)
            throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity shipment = shipmentRepository.findByIdForUpdate(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Shipment", shipmentId));
        String currentStatus = shipment.getStatus() == null ? "" : shipment.getStatus().trim().toUpperCase();
        if (!"DELIVERED".equals(currentStatus)) {
            throw new BusinessException("Solo se puede reparar inventario de envíos ya entregados (DELIVERED).");
        }
        if (shipment.getLocationId() == null) {
            throw new BusinessException("El envío no tiene kiosko destino.");
        }

        List<String> warnings = new ArrayList<>();
        List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentId(shipmentId);
        int repaired = 0;
        for (ProductShipmentDetailEntity detail : details) {
            if (detail == null || detail.getProductId() == null) {
                continue;
            }
            BigDecimal qtyExpected = resolveShipmentLineQuantity(detail);
            if (qtyExpected.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            if (repairShipmentProductLineIfMissing(shipment, detail, qtyExpected, false)) {
                repaired++;
            }
        }
        repaired += repairDeliveredShipmentPackingInventory(shipment, details, false, warnings);
        if (repaired == 0 && warnings.isEmpty()) {
            List<ProductShipmentResponse.PackingItemResponse> packingItems =
                    parsePackingItems(shipment.getPackingItems());
            if (packingItems.isEmpty()) {
                warnings.add("El envío no tiene empaques SUM- registrados (packing_items vacío). "
                        + "Revise el documento o cargue empaques manualmente en inventario kiosco.");
            }
        }
        return ShipmentReceiptRepairResponse.builder()
                .repairedLines(repaired)
                .warnings(deduplicateReconcileWarnings(warnings))
                .build();
    }

    /**
     * Cuadra entradas de envíos DELIVERED con cantidades del documento.
     * Solo elimina ENTRADAs duplicadas del envío; no agrega faltantes ni reescribe kardex
     * (use Sincronizar inventario kiosco para cargar lo que falte).
     */
    @Transactional(rollbackFor = Exception.class)
    public KioscoShipmentReconcileResponse reconcileShipmentReceiptInventory(
            Long locationId,
            Long shipmentId
    ) throws ResourceNotFoundException, BusinessException {
        requireReconcileAdminAccess();
        kioscoInventoryService.enableAdminMovementMutation();
        try {
            return reconcileShipmentReceiptInventoryInternal(locationId, shipmentId);
        } finally {
            kioscoInventoryService.disableAdminMovementMutation();
        }
    }

    private KioscoShipmentReconcileResponse reconcileShipmentReceiptInventoryInternal(
            Long locationId,
            Long shipmentId
    ) throws ResourceNotFoundException, BusinessException {
        List<ProductShipmentEntity> shipments;

        if (shipmentId != null) {
            ProductShipmentEntity shipment = shipmentRepository.findByIdForUpdate(shipmentId)
                    .orElseThrow(() -> new ResourceNotFoundException("Shipment", shipmentId));
            assertDeliveredShipment(shipment);
            if (shipment.getLocationId() == null) {
                throw new BusinessException("El envío no tiene kiosko destino.");
            }
            shipments = List.of(shipment);
        } else {
            if (locationId == null) {
                throw new BusinessException("Debes indicar el kiosko o el envío a cuadrar.");
            }
            shipments = shipmentRepository.findByStatusIgnoreCaseAndLocationId("DELIVERED", locationId);
        }

        int linesReconciled = 0;
        int duplicatesRemoved = 0;
        List<String> warnings = new ArrayList<>();
        Set<Long> affectedStockIds = new HashSet<>();
        Set<String> processedScopeKeys = new HashSet<>();

        for (ProductShipmentEntity shipment : shipments) {
            List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentId(shipment.getId());
            for (List<ProductShipmentDetailEntity> detailGroup : groupShipmentDetailsByStock(details).values()) {
                if (detailGroup.isEmpty()) {
                    continue;
                }
                ProductShipmentDetailEntity anchor = detailGroup.get(0);
                processedScopeKeys.add(sumReconcileScopeKey(
                        shipment.getId(), anchor.getProductId(), anchor.getColorId()));
                ReconcileLineResult result = reconcileShipmentDetailGroup(
                        shipment, detailGroup, affectedStockIds, warnings);
                linesReconciled += result.linesReconciled();
                duplicatesRemoved += result.duplicatesRemoved();
            }
            ReconcileLineResult packingResult = reconcileDeliveredShipmentPackingInventory(
                    shipment, details, processedScopeKeys, affectedStockIds, warnings);
            linesReconciled += packingResult.linesReconciled();
            duplicatesRemoved += packingResult.duplicatesRemoved();
        }

        Long resolvedLocationId = shipmentId != null && !shipments.isEmpty()
                ? shipments.get(0).getLocationId()
                : locationId;
        if (resolvedLocationId != null) {
            ReconcileLineResult sumResult = reconcileSumPackagingEntradasDiscoveredFromMovements(
                    resolvedLocationId, shipments, processedScopeKeys, affectedStockIds, warnings, null);
            linesReconciled += sumResult.linesReconciled();
            duplicatesRemoved += sumResult.duplicatesRemoved();
        }

        int stockRowsRecalculated = 0;
        Long replayLocationId = resolvedLocationId;
        if (replayLocationId != null) {
            for (KioscoStockEntity stock : kioscoStockRepository.findByLocationIdOrderByProductIdAscColorIdAscHardwareConditionAsc(replayLocationId)) {
                stockRowsRecalculated += kioscoInventoryService.replayMovementStockChain(stock.getId());
            }
        }

        return KioscoShipmentReconcileResponse.builder()
                .linesReconciled(linesReconciled)
                .duplicatesRemoved(duplicatesRemoved)
                .stockRowsRecalculated(stockRowsRecalculated)
                .warnings(warnings)
                .build();
    }

    /**
     * Vista previa (sin mutaciones) de lo que haría {@link #reconcileShipmentReceiptInventory}.
     */
    @Transactional(readOnly = true)
    public KioscoShipmentReconcilePreviewResponse previewShipmentReceiptInventoryReconcile(
            Long locationId,
            Long shipmentId
    ) throws ResourceNotFoundException, BusinessException {
        requireReconcileAdminAccess();

        List<ProductShipmentEntity> shipments;
        Long resolvedLocationId = locationId;

        if (shipmentId != null) {
            ProductShipmentEntity shipment = shipmentRepository.findById(shipmentId)
                    .orElseThrow(() -> new ResourceNotFoundException("Shipment", shipmentId));
            assertDeliveredShipment(shipment);
            if (shipment.getLocationId() == null) {
                throw new BusinessException("El envío no tiene kiosko destino.");
            }
            resolvedLocationId = shipment.getLocationId();
            shipments = List.of(shipment);
        } else {
            if (locationId == null) {
                throw new BusinessException("Debes indicar el kiosko o el envío a revisar.");
            }
            shipments = shipmentRepository.findByStatusIgnoreCaseAndLocationId("DELIVERED", locationId);
        }

        List<String> warnings = new ArrayList<>();
        List<KioscoShipmentReconcilePreviewResponse.PreviewLine> previewLines = new ArrayList<>();
        Set<Long> affectedStockIds = new HashSet<>();
        Set<String> processedScopeKeys = new HashSet<>();

        for (ProductShipmentEntity shipment : shipments) {
            List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentId(shipment.getId());
            for (List<ProductShipmentDetailEntity> detailGroup : groupShipmentDetailsByStock(details).values()) {
                if (detailGroup.isEmpty()) {
                    continue;
                }
                ProductShipmentDetailEntity anchor = detailGroup.get(0);
                processedScopeKeys.add(sumReconcileScopeKey(
                        shipment.getId(), anchor.getProductId(), anchor.getColorId()));
                previewShipmentDetailGroup(
                        shipment, detailGroup, affectedStockIds, warnings, previewLines);
            }
            previewDeliveredShipmentPackingInventory(
                    shipment, details, processedScopeKeys, affectedStockIds, warnings, previewLines);
        }

        if (resolvedLocationId != null) {
            reconcileSumPackagingEntradasDiscoveredFromMovements(
                    resolvedLocationId, shipments, processedScopeKeys, affectedStockIds, warnings, previewLines);
        }

        int entradasToDelete = 0;
        int entradasToTrim = 0;
        int entradasToAdd = 0;
        int mermasToDelete = 0;
        int kardexLinesToNormalize = 0;
        for (KioscoShipmentReconcilePreviewResponse.PreviewLine line : previewLines) {
            for (KioscoShipmentReconcilePreviewResponse.PreviewAction action : line.getActions()) {
                switch (action.getType()) {
                    case "DELETE_ENTRADA" -> entradasToDelete++;
                    case "TRIM_ENTRADA" -> entradasToTrim++;
                    case "ADD_ENTRADA" -> entradasToAdd++;
                    case "DELETE_MERMA" -> mermasToDelete++;
                    case "NORMALIZE_KARDEX" -> kardexLinesToNormalize++;
                    default -> { }
                }
            }
        }

        int linesWithChanges = (int) previewLines.stream()
                .filter(line -> "CHANGE".equals(line.getStatus()))
                .count();
        int linesWithWarnings = (int) previewLines.stream()
                .filter(line -> "WARNING".equals(line.getStatus()))
                .count();

        return KioscoShipmentReconcilePreviewResponse.builder()
                .locationId(resolvedLocationId)
                .shipmentId(shipmentId)
                .shipmentsReviewed(shipments.size())
                .linesWithChanges(linesWithChanges)
                .entradasToDelete(entradasToDelete)
                .entradasToTrim(entradasToTrim)
                .entradasToAdd(entradasToAdd)
                .mermasToDelete(mermasToDelete)
                .kardexLinesToNormalize(kardexLinesToNormalize)
                .stockRowsToRecalculate(affectedStockIds.size())
                .hasChanges(entradasToDelete > 0 || entradasToTrim > 0 || mermasToDelete > 0
                        || affectedStockIds.size() > 0)
                .warnings(deduplicateReconcileWarnings(warnings))
                .lines(previewLines)
                .build();
    }

    private List<String> deduplicateReconcileWarnings(List<String> warnings) {
        if (warnings == null || warnings.isEmpty()) {
            return List.of();
        }
        return new ArrayList<>(new LinkedHashSet<>(warnings));
    }

    /**
     * Cinchos FOSS comparten stock por producto+color: cuadrar una sola vez por grupo
     * (suma de lo enviado vs todas las ENTRADAs del envío), no por cada línea/talla.
     */
    private boolean shouldReconcileShipmentDetailsIndividually(List<ProductShipmentDetailEntity> details) {
        return false;
    }

    private ReconcileLineResult reconcileShipmentDetailGroup(
            ProductShipmentEntity shipment,
            List<ProductShipmentDetailEntity> details,
            Set<Long> affectedStockIds,
            List<String> warnings
    ) throws ResourceNotFoundException, BusinessException {
        if (shouldReconcileShipmentDetailsIndividually(details)) {
            int linesReconciled = 0;
            int duplicatesRemoved = 0;
            for (ProductShipmentDetailEntity detail : details) {
                if (detail == null) {
                    continue;
                }
                BigDecimal qtyExpected = resolveShipmentLineSentQuantity(detail);
                if (qtyExpected.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                ReconcileLineResult result = reconcileShipmentProductLine(
                        shipment, detail, qtyExpected, affectedStockIds, warnings);
                linesReconciled += result.linesReconciled();
                duplicatesRemoved += result.duplicatesRemoved();
            }
            return new ReconcileLineResult(linesReconciled, duplicatesRemoved);
        }
        return reconcileShipmentProductGroup(shipment, details, affectedStockIds, warnings);
    }

    private void previewShipmentDetailGroup(
            ProductShipmentEntity shipment,
            List<ProductShipmentDetailEntity> details,
            Set<Long> affectedStockIds,
            List<String> warnings,
            List<KioscoShipmentReconcilePreviewResponse.PreviewLine> previewLines
    ) {
        if (shouldReconcileShipmentDetailsIndividually(details)) {
            for (ProductShipmentDetailEntity detail : details) {
                if (detail == null) {
                    continue;
                }
                BigDecimal qtyExpected = resolveShipmentLineSentQuantity(detail);
                if (qtyExpected.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                KioscoShipmentReconcilePreviewResponse.PreviewLine line = planShipmentProductLine(
                        shipment, detail, qtyExpected, affectedStockIds, warnings);
                if (line != null) {
                    previewLines.add(line);
                }
            }
            return;
        }
        KioscoShipmentReconcilePreviewResponse.PreviewLine line = planShipmentProductGroup(
                shipment, details, affectedStockIds, warnings);
        if (line != null) {
            previewLines.add(line);
        }
    }

    private Map<String, List<ProductShipmentDetailEntity>> groupShipmentDetailsByStock(
            List<ProductShipmentDetailEntity> details
    ) {
        Map<String, List<ProductShipmentDetailEntity>> grouped = new LinkedHashMap<>();
        if (details == null) {
            return grouped;
        }
        for (ProductShipmentDetailEntity detail : details) {
            if (detail == null || detail.getProductId() == null) {
                continue;
            }
            String key = detail.getProductId() + ":" + (detail.getColorId() != null ? detail.getColorId() : "null");
            grouped.computeIfAbsent(key, ignored -> new ArrayList<>()).add(detail);
        }
        return grouped;
    }

    private KioscoShipmentReconcilePreviewResponse.PreviewLine planShipmentProductGroup(
            ProductShipmentEntity shipment,
            List<ProductShipmentDetailEntity> details,
            Set<Long> affectedStockIds,
            List<String> warnings
    ) {
        ShipmentProductGroupQty groupQty = resolveShipmentProductGroupQty(details);
        if (groupQty.expected() <= 0) {
            return null;
        }
        ProductShipmentDetailEntity anchor = details.get(0);
        String lineRef = shipmentReceiptLineReference(shipment, anchor);
        String lineType = isPackagingProductId(anchor.getProductId()) ? "PACKING" : "PRODUCT";
        return planShipmentEntradaQuantities(
                shipment,
                anchor.getProductId(),
                anchor.getColorId(),
                lineRef,
                groupQty.expected(),
                groupQty.sentQty(),
                null,
                lineType,
                affectedStockIds,
                warnings,
                true);
    }

    private ReconcileLineResult reconcileShipmentProductGroup(
            ProductShipmentEntity shipment,
            List<ProductShipmentDetailEntity> details,
            Set<Long> affectedStockIds,
            List<String> warnings
    ) throws ResourceNotFoundException, BusinessException {
        ShipmentProductGroupQty groupQty = resolveShipmentProductGroupQty(details);
        if (groupQty.expected() <= 0) {
            return new ReconcileLineResult(0, 0);
        }
        ProductShipmentDetailEntity anchor = details.get(0);
        String lineRef = shipmentReceiptLineReference(shipment, anchor);
        return reconcileShipmentEntradaQuantities(
                shipment,
                anchor.getProductId(),
                anchor.getColorId(),
                lineRef,
                groupQty.expected(),
                groupQty.sentQty(),
                null,
                "Recepcion de envio en kiosko",
                affectedStockIds,
                warnings,
                true);
    }

    private record ShipmentProductGroupQty(int expected, Integer sentQty) {}

    private ShipmentProductGroupQty resolveShipmentProductGroupQty(List<ProductShipmentDetailEntity> details) {
        int expected = 0;
        int sentQty = 0;
        boolean hasSent = false;
        for (ProductShipmentDetailEntity detail : details) {
            if (detail == null) {
                continue;
            }
            BigDecimal sent = resolveShipmentLineSentQuantity(detail);
            if (sent.compareTo(BigDecimal.ZERO) > 0) {
                expected += sent.intValue();
                sentQty += sent.intValue();
                hasSent = true;
            }
        }
        return new ShipmentProductGroupQty(expected, hasSent ? sentQty : null);
    }

    private boolean isPackagingProductId(Long productId) {
        if (productId == null) {
            return false;
        }
        return productRepository.findById(productId)
                .map(ProductEntity::getCode)
                .map(ProductCinchoType::isPackagingProductCode)
                .orElse(false);
    }

    private KioscoShipmentReconcilePreviewResponse.PreviewLine planShipmentProductLine(
            ProductShipmentEntity shipment,
            ProductShipmentDetailEntity detail,
            BigDecimal qtyExpected,
            Set<Long> affectedStockIds,
            List<String> warnings
    ) {
        String lineRef = shipmentReceiptLineReference(shipment, detail);
        String sizeKey = detail.getSizeLabel() != null ? detail.getSizeLabel().trim() : "";
        String sizeKeyForInventory = sizeKey.isEmpty() ? null : sizeKey;
        return planShipmentEntradaQuantities(
                shipment,
                detail.getProductId(),
                detail.getColorId(),
                lineRef,
                qtyExpected.intValue(),
                resolveShipmentLineSentQuantity(detail).intValue(),
                sizeKeyForInventory,
                "PRODUCT",
                affectedStockIds,
                warnings,
                false);
    }

    private void previewDeliveredShipmentPackingInventory(
            ProductShipmentEntity shipment,
            List<ProductShipmentDetailEntity> details,
            Set<String> processedScopeKeys,
            Set<Long> affectedStockIds,
            List<String> warnings,
            List<KioscoShipmentReconcilePreviewResponse.PreviewLine> previewLines
    ) {
        List<ProductShipmentResponse.PackingItemResponse> packingItems = parsePackingItems(shipment.getPackingItems());
        if (packingItems.isEmpty()) {
            return;
        }

        for (ProductShipmentResponse.PackingItemResponse item : packingItems) {
            if (item == null || item.getMaterialId() == null || item.getQuantity() == null) {
                continue;
            }
            if (item.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            Optional<ProductEntity> productOpt = resolvePackagingProductFromMaterial(item.getMaterialId());
            if (productOpt.isEmpty()) {
                MaterialEntity material = materialRepository.findById(item.getMaterialId()).orElse(null);
                String materialSku = material != null && material.getSku() != null
                        ? material.getSku().trim() : ("material#" + item.getMaterialId());
                warnings.add("Empaque SUM- " + materialSku + ": no se encontró producto SUM- en catálogo.");
                continue;
            }
            ProductEntity product = productOpt.get();
            processedScopeKeys.add(sumReconcileScopeKey(shipment.getId(), product.getId(), null));
            String lineRef = shipmentPackingLineReference(shipment, item.getMaterialId());
            KioscoShipmentReconcilePreviewResponse.PreviewLine line = planShipmentEntradaQuantities(
                    shipment,
                    product.getId(),
                    null,
                    lineRef,
                    item.getQuantity().intValue(),
                    item.getQuantity().intValue(),
                    null,
                    "PACKING",
                    affectedStockIds,
                    warnings,
                    true);
            if (line != null) {
                previewLines.add(line);
            }
        }
    }

    private Set<Long> buildPackingSkipProductIds(
            ProductShipmentEntity shipment,
            List<ProductShipmentDetailEntity> details
    ) {
        Set<Long> receivedProductIds = new HashSet<>();
        if (details == null) {
            return receivedProductIds;
        }
        for (ProductShipmentDetailEntity detail : details) {
            if (detail == null || detail.getProductId() == null) {
                continue;
            }
            BigDecimal qtyExpected = resolveShipmentLineQuantity(detail);
            if (qtyExpected.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            String lineRef = shipmentReceiptLineReference(shipment, detail);
            if (kioscoInventoryService.hasShipmentReceiptLineApplied(
                    shipment.getLocationId(), shipment.getId(), lineRef)) {
                receivedProductIds.add(detail.getProductId());
            }
        }
        return receivedProductIds;
    }

    private KioscoShipmentReconcilePreviewResponse.PreviewLine planShipmentEntradaQuantities(
            ProductShipmentEntity shipment,
            Long productId,
            Long colorId,
            String lineRef,
            int expected,
            Integer sentQty,
            String sizeKeyForInventory,
            String lineType,
            Set<Long> affectedStockIds,
            List<String> warnings,
            boolean mergeAllProductShipmentEntradas
    ) {
        Long locationId = shipment.getLocationId();
        List<KioscoMovementEntity> movements = resolveShipmentEntradaMovementsForReconcile(
                locationId, shipment.getId(), lineRef, productId, colorId, shipment, mergeAllProductShipmentEntradas);
        int sumQty = movements.stream().mapToInt(m -> m.getQuantity() != null ? m.getQuantity() : 0).sum();
        expected = reconcileExpectedEntradaQty(expected, sentQty, sumQty, movements.size());
        if (expected <= 0 && sentQty != null && sentQty > 0) {
            expected = sentQty;
        }
        int stockQty = resolveKioscoStockQtyForReconcile(locationId, productId, colorId);
        int sentBaseline = sentQty != null && sentQty > 0 ? sentQty : expected;

        List<KioscoShipmentReconcilePreviewResponse.PreviewAction> actions = new ArrayList<>();

        if (sumQty <= expected) {
            List<KioscoMovementEntity> mermaRows = kioscoMovementRepository.findShipmentReconcileMermaMovements(
                    locationId, shipment.getId(), lineRef, productId, colorId);
            if (!mermaRows.isEmpty()) {
                String productLabel = resolveProductLabel(productId);
                warnings.add(productLabel + ": hay MERMA de cuadre previo pero las ENTRADAs ya cuadran con el documento. "
                        + "No se eliminará la MERMA hasta detectar ENTRADAs duplicadas (evita inflar Fin.).");
            }
            if (movements.size() > 1 && sumQty <= expected) {
                String productLabel = resolveProductLabel(productId);
                warnings.add(productLabel + ": " + movements.size() + " ENTRADA(s) suman " + sumQty
                        + " (enviado " + sentBaseline + "). Revise si hay recepción duplicada.");
                return buildPreviewLine(
                        shipment, productId, colorId, lineType, sentBaseline, sumQty, movements.size(), stockQty,
                        sumQty > sentBaseline ? "CHANGE" : "WARNING",
                        sumQty > sentBaseline
                                ? List.of(recalculateStockPreviewAction())
                                : List.of());
            }
            if (sentBaseline > 0 && stockQty > sentBaseline && sumQty <= sentBaseline) {
                String productLabel = resolveProductLabel(productId);
                ProductEntity product = productRepository.findById(productId).orElse(null);
                boolean foss = CinchoProductUtils.isFossCinchoProduct(product);
                warnings.add(productLabel + ": stock kiosco=" + stockQty + " supera lo enviado ("
                        + sentBaseline + ") aunque ENTRADAs suman " + sumQty + "."
                        + (foss
                        ? " Se recalculará stock y se limpiará sizes_data inflado."
                        : " Corrija con ajuste por talla si sizes_data quedó duplicado."));
                trackAffectedStockIds(movements, locationId, productId, colorId, affectedStockIds);
                return buildPreviewLine(
                        shipment, productId, colorId, lineType, sentBaseline, sumQty, movements.size(), stockQty,
                        foss ? "CHANGE" : "WARNING",
                        foss ? List.of(recalculateStockPreviewAction()) : List.of());
            }
            if (stockQty > sentBaseline && movements.isEmpty()) {
                String productLabel = resolveProductLabel(productId);
                ProductEntity product = productRepository.findById(productId).orElse(null);
                boolean foss = CinchoProductUtils.isFossCinchoProduct(product);
                warnings.add(productLabel + ": stock kiosco=" + stockQty
                        + " supera lo enviado (" + sentBaseline + ") y no hay ENTRADAs enlazadas a este envío."
                        + (foss
                        ? " Se recalculará stock y se limpiará sizes_data inflado."
                        : " Revise recepciones manuales o use ajuste de inventario."));
                trackAffectedStockIds(movements, locationId, productId, colorId, affectedStockIds);
                return buildPreviewLine(
                        shipment, productId, colorId, lineType, sentBaseline, sumQty, movements.size(), stockQty,
                        foss ? "CHANGE" : "WARNING",
                        foss ? List.of(recalculateStockPreviewAction()) : List.of());
            }
            return null;
        }

        List<KioscoMovementEntity> mermaRows = kioscoMovementRepository.findShipmentReconcileMermaMovements(
                locationId, shipment.getId(), lineRef, productId, colorId);
        for (KioscoMovementEntity merma : mermaRows) {
            actions.add(KioscoShipmentReconcilePreviewResponse.PreviewAction.builder()
                    .type("DELETE_MERMA")
                    .movementId(merma.getId())
                    .quantity(merma.getQuantity())
                    .label("Eliminar MERMA de cuadre previo #" + merma.getId()
                            + (merma.getQuantity() != null ? " (" + merma.getQuantity() + " u.)" : ""))
                    .build());
        }

        {
            String productLabel = resolveProductLabel(productId);
            warnings.add(productLabel + ": " + movements.size() + " ENTRADA(s) suman " + sumQty
                    + " (esperado " + expected + "). Se eliminarán duplicados.");
            KioscoInventoryService.EntradaPrunePlan prunePlan =
                    kioscoInventoryService.planPruneExcessShipmentEntradas(movements, expected);
            for (KioscoInventoryService.PlannedEntradaAction planned : prunePlan.actions()) {
                actions.add(KioscoShipmentReconcilePreviewResponse.PreviewAction.builder()
                        .type(planned.type())
                        .movementId(planned.movementId())
                        .quantity(planned.quantity())
                        .label(planned.label())
                        .build());
            }
        }

        if (actions.isEmpty()) {
            return null;
        }

        trackAffectedStockIds(movements, locationId, productId, colorId, affectedStockIds);
        actions.add(KioscoShipmentReconcilePreviewResponse.PreviewAction.builder()
                .type("RECALCULATE_STOCK")
                .label("Recalcular cadena de stock del producto")
                .build());

        return buildPreviewLine(
                shipment,
                productId,
                colorId,
                lineType,
                expected,
                sumQty,
                movements.size(),
                resolveKioscoStockQtyForReconcile(locationId, productId, colorId),
                "CHANGE",
                actions);
    }

    private KioscoShipmentReconcilePreviewResponse.PreviewAction recalculateStockPreviewAction() {
        return KioscoShipmentReconcilePreviewResponse.PreviewAction.builder()
                .type("RECALCULATE_STOCK")
                .label("Recalcular cadena de stock del producto")
                .build();
    }

    private int resolveKioscoStockQtyForReconcile(Long locationId, Long productId, Long colorId) {
        if (locationId == null || productId == null) {
            return 0;
        }
        return kioscoStockRepository.findByLocationIdAndProductIdAndColorIdOrderByHardwareConditionAsc(
                        locationId, productId, colorId).stream()
                .mapToInt(stock -> kioscoInventoryService.resolveInventarioFinal(stock, stock.getProduct()))
                .sum();
    }

    private KioscoShipmentReconcilePreviewResponse.PreviewLine buildPreviewLine(
            ProductShipmentEntity shipment,
            Long productId,
            Long colorId,
            String lineType,
            int expected,
            int sumQty,
            int movementCount,
            int stockQty,
            String status,
            List<KioscoShipmentReconcilePreviewResponse.PreviewAction> actions
    ) {
        ProductEntity product = productRepository.findById(productId).orElse(null);
        String colorName = null;
        if (colorId != null) {
            ColorEntity color = colorRepository.findById(colorId).orElse(null);
            colorName = color != null ? color.getName() : null;
        }
        return KioscoShipmentReconcilePreviewResponse.PreviewLine.builder()
                .shipmentId(shipment.getId())
                .shipmentNumber(shipment.getShipmentNumber())
                .lineType(lineType)
                .productId(productId)
                .productCode(product != null ? product.getCode() : null)
                .productName(product != null ? product.getName() : null)
                .colorId(colorId)
                .colorName(colorName)
                .qtyExpected(expected)
                .currentEntradaSum(sumQty)
                .movementCount(movementCount)
                .currentStockQty(stockQty)
                .status(status)
                .actions(actions)
                .build();
    }

    private record ReconcileLineResult(int linesReconciled, int duplicatesRemoved) {}

    private void requireReconcileAdminAccess() throws BusinessException {
        Long userId = securityUtil.getCurrentUserId();
        if (userId == null) {
            throw new BusinessException("Debes iniciar sesión.");
        }
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> new BusinessException("Usuario no encontrado."));
        if (!KioskAccessHelper.hasAllKiosksAccess(user)) {
            throw new BusinessException("Solo administradores pueden cuadrar inventario desde envíos.");
        }
    }

    private void assertDeliveredShipment(ProductShipmentEntity shipment) throws BusinessException {
        String currentStatus = shipment.getStatus() == null ? "" : shipment.getStatus().trim().toUpperCase();
        if (!"DELIVERED".equals(currentStatus)) {
            throw new BusinessException("Solo se puede cuadrar inventario de envíos ya entregados (DELIVERED).");
        }
    }

    private ReconcileLineResult reconcileShipmentProductLine(
            ProductShipmentEntity shipment,
            ProductShipmentDetailEntity detail,
            BigDecimal qtyExpected,
            Set<Long> affectedStockIds,
            List<String> warnings
    ) throws ResourceNotFoundException, BusinessException {
        String lineRef = shipmentReceiptLineReference(shipment, detail);
        String sizeKey = detail.getSizeLabel() != null ? detail.getSizeLabel().trim() : "";
        String sizeKeyForInventory = sizeKey.isEmpty() ? null : sizeKey;
        return reconcileShipmentEntradaQuantities(
                shipment,
                detail.getProductId(),
                detail.getColorId(),
                lineRef,
                resolveShipmentLineSentQuantity(detail).intValue(),
                detail.getQuantity() != null ? detail.getQuantity().intValue() : null,
                sizeKeyForInventory,
                "Recepcion de envio en kiosko",
                affectedStockIds,
                warnings,
                false);
    }

    private ReconcileLineResult reconcileDeliveredShipmentPackingInventory(
            ProductShipmentEntity shipment,
            List<ProductShipmentDetailEntity> details,
            Set<String> processedScopeKeys,
            Set<Long> affectedStockIds,
            List<String> warnings
    ) throws ResourceNotFoundException, BusinessException {
        List<ProductShipmentResponse.PackingItemResponse> packingItems = parsePackingItems(shipment.getPackingItems());
        if (packingItems.isEmpty()) {
            return new ReconcileLineResult(0, 0);
        }

        int linesReconciled = 0;
        int duplicatesRemoved = 0;
        for (ProductShipmentResponse.PackingItemResponse item : packingItems) {
            if (item == null || item.getMaterialId() == null || item.getQuantity() == null) {
                continue;
            }
            if (item.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            Optional<ProductEntity> productOpt = resolvePackagingProductFromMaterial(item.getMaterialId());
            if (productOpt.isEmpty()) {
                MaterialEntity material = materialRepository.findById(item.getMaterialId()).orElse(null);
                String materialSku = material != null && material.getSku() != null
                        ? material.getSku().trim() : ("material#" + item.getMaterialId());
                warnings.add("Empaque SUM- " + materialSku + ": no se encontró producto SUM- en catálogo.");
                continue;
            }
            ProductEntity product = productOpt.get();
            processedScopeKeys.add(sumReconcileScopeKey(shipment.getId(), product.getId(), null));
            ReconcileLineResult result = reconcileShipmentPackingLine(
                    shipment, product, item.getMaterialId(), item.getQuantity(), affectedStockIds, warnings);
            linesReconciled += result.linesReconciled();
            duplicatesRemoved += result.duplicatesRemoved();
        }
        return new ReconcileLineResult(linesReconciled, duplicatesRemoved);
    }

    private ReconcileLineResult reconcileShipmentPackingLine(
            ProductShipmentEntity shipment,
            ProductEntity product,
            Long materialId,
            BigDecimal qtyExpected,
            Set<Long> affectedStockIds,
            List<String> warnings
    ) throws ResourceNotFoundException, BusinessException {
        String lineRef = shipmentPackingLineReference(shipment, materialId);
        return reconcileShipmentEntradaQuantities(
                shipment,
                product.getId(),
                null,
                lineRef,
                qtyExpected.intValue(),
                qtyExpected.intValue(),
                null,
                "Recepcion de empaque SUM- en kiosko",
                affectedStockIds,
                warnings,
                true);
    }

    private ReconcileLineResult reconcileShipmentEntradaQuantities(
            ProductShipmentEntity shipment,
            Long productId,
            Long colorId,
            String lineRef,
            int expected,
            Integer sentQty,
            String sizeKeyForInventory,
            String kardexDescription,
            Set<Long> affectedStockIds,
            List<String> warnings,
            boolean mergeAllProductShipmentEntradas
    ) throws ResourceNotFoundException, BusinessException {
        Long locationId = shipment.getLocationId();

        List<KioscoMovementEntity> movements = resolveShipmentEntradaMovementsForReconcile(
                locationId, shipment.getId(), lineRef, productId, colorId, shipment, mergeAllProductShipmentEntradas);
        int sumQty = movements.stream().mapToInt(m -> m.getQuantity() != null ? m.getQuantity() : 0).sum();
        expected = reconcileExpectedEntradaQty(expected, sentQty, sumQty, movements.size());
        if (expected <= 0 && sentQty != null && sentQty > 0) {
            expected = sentQty;
        }

        int linesReconciled = 0;
        int duplicatesRemoved = 0;

        int stockQty = resolveKioscoStockQtyForReconcile(locationId, productId, colorId);
        int sentBaseline = sentQty != null && sentQty > 0 ? sentQty : expected;
        if (sumQty <= expected) {
            List<KioscoMovementEntity> pendingMerma = kioscoMovementRepository.findShipmentReconcileMermaMovements(
                    locationId, shipment.getId(), lineRef, productId, colorId);
            if (!pendingMerma.isEmpty()) {
                warnings.add(resolveProductLabel(productId) + ": hay MERMA de cuadre previo pero las ENTRADAs "
                        + "ya cuadran con el documento. No se tocó la MERMA para no inflar Fin.");
            }
            if (movements.size() > 1 && sumQty <= expected) {
                warnings.add(resolveProductLabel(productId) + ": " + movements.size()
                        + " ENTRADA(s) del envío suman " + sumQty + " (enviado " + sentBaseline
                        + "). Revise si hay recepción duplicada.");
            } else if (sentBaseline > 0 && stockQty > sentBaseline && sumQty <= sentBaseline) {
                ProductEntity product = productRepository.findById(productId).orElse(null);
                boolean foss = CinchoProductUtils.isFossCinchoProduct(product);
                warnings.add(resolveProductLabel(productId) + ": stock kiosco=" + stockQty + " supera lo enviado ("
                        + sentBaseline + ") aunque ENTRADAs suman " + sumQty + "."
                        + (foss
                        ? " Se recalculará stock al finalizar el cuadre."
                        : " Corrija con ajuste por talla si sizes_data quedó duplicado."));
                trackAffectedStockIds(movements, locationId, productId, colorId, affectedStockIds);
            } else if (stockQty > sentBaseline && movements.isEmpty()) {
                ProductEntity product = productRepository.findById(productId).orElse(null);
                boolean foss = CinchoProductUtils.isFossCinchoProduct(product);
                warnings.add(resolveProductLabel(productId) + ": stock kiosco=" + stockQty
                        + " supera lo enviado (" + sentBaseline + ") y no hay ENTRADAs enlazadas a este envío."
                        + (foss
                        ? " Se recalculará stock al finalizar el cuadre."
                        : " Revise recepciones manuales o use ajuste de inventario."));
                trackAffectedStockIds(movements, locationId, productId, colorId, affectedStockIds);
            }
            return new ReconcileLineResult(linesReconciled, duplicatesRemoved);
        }

        duplicatesRemoved += kioscoInventoryService.deleteShipmentReconcileMermaMovements(
                locationId, shipment.getId(), lineRef, productId, colorId);

        String productLabel = resolveProductLabel(productId);
        warnings.add(productLabel + ": " + movements.size() + " ENTRADA(s) suman " + sumQty
                + " (esperado " + expected + "). Se eliminarán duplicados.");

        int removedEntradas = kioscoInventoryService.pruneExcessShipmentEntradas(movements, expected);
        duplicatesRemoved += removedEntradas;
        if (duplicatesRemoved > 0) {
            linesReconciled = 1;
        } else if (movements.size() > 1) {
            throw new BusinessException(
                    "Se detectaron " + movements.size() + " ENTRADAs (suma " + sumQty
                            + ", esperado " + expected + ") pero no se pudieron eliminar. "
                            + "Verifique que ejecutó migration-kiosco-movement-admin-delete.sql en la base de datos.");
        }

        trackAffectedStockIds(movements, locationId, productId, colorId, affectedStockIds);
        return new ReconcileLineResult(linesReconciled, duplicatesRemoved);
    }

    /**
     * Busca todas las ENTRADAs del envío para cuadrar/prune, sin ocultar duplicados
     * por filtro parcial de línea en el motivo.
     */
    private List<KioscoMovementEntity> resolveShipmentEntradaMovementsForReconcile(
            Long locationId,
            Long shipmentId,
            String lineRef,
            Long productId,
            Long colorId,
            ProductShipmentEntity shipment,
            boolean mergeAllProductShipmentEntradas
    ) {
        LinkedHashMap<Long, KioscoMovementEntity> merged = new LinkedHashMap<>();

        Optional<KioscoStockEntity> stockOpt = resolveStockForShipmentLine(locationId, productId, colorId);
        if (stockOpt.isPresent()) {
            Long stockId = stockOpt.get().getId();
            if (mergeAllProductShipmentEntradas) {
                mergeShipmentEntradaMovements(merged, kioscoMovementRepository.findShipmentEntradasByStockAndShipment(
                        stockId, shipmentId));
            } else {
                mergeShipmentEntradaMovements(merged, filterEntradasForShipmentLine(
                        kioscoMovementRepository.findShipmentEntradasByStockAndShipment(stockId, shipmentId),
                        lineRef,
                        true));
            }
            if (merged.isEmpty() && shipment != null) {
                String shipmentNumber = shipment.getShipmentNumber() != null
                        ? shipment.getShipmentNumber().trim() : null;
                if (shipmentNumber != null && !shipmentNumber.isBlank()) {
                    List<KioscoMovementEntity> byToken = kioscoMovementRepository.findShipmentEntradasByStockAndReasonToken(
                            stockId, shipmentNumber);
                    mergeShipmentEntradaMovements(merged, mergeAllProductShipmentEntradas
                            ? byToken
                            : filterEntradasForShipmentLine(byToken, lineRef, true));
                }
            }
        }

        if (mergeAllProductShipmentEntradas) {
            mergeShipmentEntradaMovements(merged, kioscoMovementRepository.findShipmentEntradaMovementsByProduct(
                    locationId, shipmentId, productId, colorId));
        }
        mergeShipmentEntradaMovements(merged, kioscoMovementRepository.findShipmentEntradaMovements(
                locationId, shipmentId, lineRef));
        if (lineRef != null && !lineRef.isBlank()) {
            mergeShipmentEntradaMovements(merged, kioscoMovementRepository.findShipmentEntradaMovements(
                    locationId, shipmentId, KioscoInventoryService.shipmentReceiptLineReason(lineRef)));
        }
        mergeShipmentEntradaMovements(merged, findShipmentEntradaMovementsFallback(
                locationId, shipmentId, productId, colorId, shipment, lineRef, mergeAllProductShipmentEntradas));

        if (merged.isEmpty() && !mergeAllProductShipmentEntradas) {
            return resolveShipmentEntradaMovementsForReconcile(
                    locationId, shipmentId, lineRef, productId, colorId, shipment, true);
        }

        return merged.values().stream()
                .sorted(Comparator
                        .comparing(KioscoMovementEntity::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(KioscoMovementEntity::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    private void mergeShipmentEntradaMovements(
            LinkedHashMap<Long, KioscoMovementEntity> target,
            List<KioscoMovementEntity> movements
    ) {
        if (movements == null) {
            return;
        }
        for (KioscoMovementEntity movement : movements) {
            if (movement != null && movement.getId() != null) {
                target.putIfAbsent(movement.getId(), movement);
            }
        }
    }

    private int reconcileExpectedEntradaQty(int documentExpected, Integer sentQty, int sumQty, int movementCount) {
        if (sentQty != null && sentQty > 0) {
            if (sumQty > sentQty) {
                return sentQty;
            }
            if (movementCount > 1 && sumQty >= sentQty) {
                return sentQty;
            }
            if (documentExpected > sentQty) {
                return sentQty;
            }
        }
        return documentExpected;
    }

    private BigDecimal resolveShipmentLineSentQuantity(ProductShipmentDetailEntity detail) {
        if (detail == null || detail.getQuantity() == null) {
            return BigDecimal.ZERO;
        }
        return detail.getQuantity().compareTo(BigDecimal.ZERO) > 0
                ? detail.getQuantity()
                : BigDecimal.ZERO;
    }

    private List<KioscoMovementEntity> resolveShipmentEntradaMovements(
            Long locationId,
            Long shipmentId,
            String lineRef,
            Long productId,
            Long colorId,
            ProductShipmentEntity shipment
    ) {
        Optional<KioscoStockEntity> stockOpt = resolveStockForShipmentLine(locationId, productId, colorId);
        if (stockOpt.isPresent()) {
            Long stockId = stockOpt.get().getId();
            List<KioscoMovementEntity> byStock = kioscoMovementRepository.findShipmentEntradasByStockAndShipment(
                    stockId, shipmentId);
            if (byStock.isEmpty() && shipment != null) {
                String shipmentNumber = shipment.getShipmentNumber() != null
                        ? shipment.getShipmentNumber().trim() : null;
                if (shipmentNumber != null && !shipmentNumber.isBlank()) {
                    byStock = kioscoMovementRepository.findShipmentEntradasByStockAndReasonToken(
                            stockId, shipmentNumber);
                }
            }
            if (!byStock.isEmpty()) {
                return filterEntradasForShipmentLine(byStock, lineRef);
            }
        }

        List<KioscoMovementEntity> byLine = kioscoMovementRepository.findShipmentEntradaMovements(
                locationId, shipmentId, lineRef);
        if (!byLine.isEmpty()) {
            return byLine;
        }
        String lineReasonKey = KioscoInventoryService.shipmentReceiptLineReason(lineRef);
        byLine = kioscoMovementRepository.findShipmentEntradaMovements(locationId, shipmentId, lineReasonKey);
        if (!byLine.isEmpty()) {
            return byLine;
        }
        return findShipmentEntradaMovementsFallback(
                locationId, shipmentId, productId, colorId, shipment, lineRef, true);
    }

    private String sumReconcileScopeKey(Long shipmentId, Long productId, Long colorId) {
        return shipmentId + ":" + productId + ":" + (colorId != null ? colorId : "null");
    }

    private record SumExpectedQty(int expected, Integer sentQty, String lineRef) {}

    /**
     * Cuadra SUM- detectados por movimientos ENTRADA en BD aunque packing_items falte o el producto
     * no se resolvió desde material en la vista previa (solo lectura).
     */
    private ReconcileLineResult reconcileSumPackagingEntradasDiscoveredFromMovements(
            Long locationId,
            List<ProductShipmentEntity> shipments,
            Set<String> processedScopeKeys,
            Set<Long> affectedStockIds,
            List<String> warnings,
            List<KioscoShipmentReconcilePreviewResponse.PreviewLine> previewLines
    ) throws ResourceNotFoundException, BusinessException {
        if (locationId == null || shipments == null || shipments.isEmpty()) {
            return new ReconcileLineResult(0, 0);
        }
        List<Long> shipmentIds = shipments.stream()
                .map(ProductShipmentEntity::getId)
                .filter(Objects::nonNull)
                .toList();
        if (shipmentIds.isEmpty()) {
            return new ReconcileLineResult(0, 0);
        }

        Map<Long, ProductShipmentEntity> shipmentById = shipments.stream()
                .filter(s -> s.getId() != null)
                .collect(Collectors.toMap(ProductShipmentEntity::getId, s -> s, (a, b) -> a));

        List<KioscoMovementEntity> sumMovements = kioscoMovementRepository.findSumPackagingEntradasForShipments(
                locationId, shipmentIds);
        LinkedHashMap<Long, KioscoMovementEntity> movementById = new LinkedHashMap<>();
        for (KioscoMovementEntity movement : sumMovements) {
            if (movement != null && movement.getId() != null) {
                movementById.putIfAbsent(movement.getId(), movement);
            }
        }
        for (KioscoMovementEntity movement : kioscoMovementRepository.findSumPackagingEntradasWithoutReference(locationId)) {
            if (movement == null || movement.getId() == null) {
                continue;
            }
            Long inferredShipmentId = resolveShipmentIdFromReason(movement.getReason(), shipments);
            if (inferredShipmentId == null || !shipmentIds.contains(inferredShipmentId)) {
                continue;
            }
            movementById.putIfAbsent(movement.getId(), movement);
        }
        if (movementById.isEmpty()) {
            return new ReconcileLineResult(0, 0);
        }

        Map<String, List<KioscoMovementEntity>> grouped = new LinkedHashMap<>();
        for (KioscoMovementEntity movement : movementById.values()) {
            if (movement == null || movement.getKioscoStockId() == null) {
                continue;
            }
            Long shipmentIdForMovement = movement.getReferenceId();
            if (shipmentIdForMovement == null) {
                shipmentIdForMovement = resolveShipmentIdFromReason(movement.getReason(), shipments);
            }
            if (shipmentIdForMovement == null) {
                continue;
            }
            KioscoStockEntity stock = kioscoStockRepository.findById(movement.getKioscoStockId()).orElse(null);
            if (stock == null || stock.getProductId() == null) {
                continue;
            }
            String scopeKey = sumReconcileScopeKey(shipmentIdForMovement, stock.getProductId(), stock.getColorId());
            grouped.computeIfAbsent(scopeKey, key -> new ArrayList<>()).add(movement);
        }
        if (grouped.isEmpty()) {
            return new ReconcileLineResult(0, 0);
        }

        int linesReconciled = 0;
        int duplicatesRemoved = 0;
        for (Map.Entry<String, List<KioscoMovementEntity>> entry : grouped.entrySet()) {
            if (processedScopeKeys.contains(entry.getKey())) {
                continue;
            }
            List<KioscoMovementEntity> scopeMovements = entry.getValue();
            if (scopeMovements.isEmpty()) {
                continue;
            }
            KioscoMovementEntity sample = scopeMovements.get(0);
            Long shipmentIdForScope = sample.getReferenceId();
            if (shipmentIdForScope == null) {
                shipmentIdForScope = resolveShipmentIdFromReason(sample.getReason(), shipments);
            }
            ProductShipmentEntity shipment = shipmentIdForScope != null
                    ? shipmentById.get(shipmentIdForScope) : null;
            if (shipment == null) {
                continue;
            }
            KioscoStockEntity stock = kioscoStockRepository.findById(sample.getKioscoStockId()).orElse(null);
            if (stock == null) {
                continue;
            }

            SumExpectedQty expectedQty = resolveSumExpectedQuantities(shipment, stock.getProductId());
            int expected = expectedQty.expected();
            Integer sentQty = expectedQty.sentQty();
            String lineRef = expectedQty.lineRef();
            if (lineRef == null || lineRef.isBlank()) {
                lineRef = extractShipmentLineRefFromReason(sample.getReason());
            }
            if (lineRef == null || lineRef.isBlank()) {
                lineRef = shipment.getShipmentNumber() != null
                        ? shipment.getShipmentNumber().trim() + "#SUM" + stock.getProductId()
                        : "ENV#SUM" + stock.getProductId();
            }
            if (expected <= 0) {
                int sumQty = scopeMovements.stream().mapToInt(m -> m.getQuantity() != null ? m.getQuantity() : 0).sum();
                int stockQty = resolveKioscoStockQty(locationId, stock.getProductId(), stock.getColorId());
                if (scopeMovements.size() <= 1 && sumQty <= stockQty) {
                    continue;
                }
            }

            processedScopeKeys.add(entry.getKey());
            if (previewLines != null) {
                KioscoShipmentReconcilePreviewResponse.PreviewLine line = planShipmentEntradaQuantities(
                        shipment,
                        stock.getProductId(),
                        stock.getColorId(),
                        lineRef,
                        expected,
                        sentQty,
                        null,
                        "PACKING",
                        affectedStockIds,
                        warnings,
                        true);
                if (line != null) {
                    previewLines.add(line);
                }
            } else {
                ReconcileLineResult result = reconcileShipmentEntradaQuantities(
                        shipment,
                        stock.getProductId(),
                        stock.getColorId(),
                        lineRef,
                        expected,
                        sentQty,
                        null,
                        "Recepcion de empaque SUM- en kiosko",
                        affectedStockIds,
                        warnings,
                        true);
                linesReconciled += result.linesReconciled();
                duplicatesRemoved += result.duplicatesRemoved();
            }
        }
        return new ReconcileLineResult(linesReconciled, duplicatesRemoved);
    }

    private SumExpectedQty resolveSumExpectedQuantities(ProductShipmentEntity shipment, Long productId) {
        if (shipment == null || productId == null) {
            return new SumExpectedQty(0, null, null);
        }
        List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentId(shipment.getId());
        for (ProductShipmentDetailEntity detail : details) {
            if (detail == null || !Objects.equals(detail.getProductId(), productId)) {
                continue;
            }
            BigDecimal qty = resolveShipmentLineQuantity(detail);
            if (qty.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            Integer sentQty = detail.getQuantity() != null ? detail.getQuantity().intValue() : qty.intValue();
            return new SumExpectedQty(
                    qty.intValue(),
                    sentQty,
                    shipmentReceiptLineReference(shipment, detail));
        }
        for (ProductShipmentResponse.PackingItemResponse item : parsePackingItems(shipment.getPackingItems())) {
            if (item == null || item.getMaterialId() == null || item.getQuantity() == null) {
                continue;
            }
            if (item.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            Optional<ProductEntity> productOpt = resolvePackagingProductFromMaterial(item.getMaterialId());
            if (productOpt.isEmpty() || !Objects.equals(productOpt.get().getId(), productId)) {
                continue;
            }
            int qty = item.getQuantity().intValue();
            return new SumExpectedQty(
                    qty,
                    qty,
                    shipmentPackingLineReference(shipment, item.getMaterialId()));
        }
        return new SumExpectedQty(0, null, null);
    }

    private String extractShipmentLineRefFromReason(String reason) {
        if (reason == null || reason.isBlank()) {
            return null;
        }
        String marker = KioscoInventoryService.SHIPMENT_RECEIPT_LINE_PREFIX;
        int idx = reason.indexOf(marker);
        if (idx < 0) {
            return null;
        }
        String tail = reason.substring(idx + marker.length()).trim();
        int end = tail.indexOf(' ');
        return end > 0 ? tail.substring(0, end).trim() : tail;
    }

    private Long resolveShipmentIdFromReason(String reason, List<ProductShipmentEntity> shipments) {
        if (reason == null || reason.isBlank() || shipments == null) {
            return null;
        }
        for (ProductShipmentEntity shipment : shipments) {
            if (shipment == null || shipment.getId() == null) {
                continue;
            }
            String shipmentNumber = shipment.getShipmentNumber() != null
                    ? shipment.getShipmentNumber().trim() : null;
            if (shipmentNumber != null && !shipmentNumber.isBlank() && reason.contains(shipmentNumber)) {
                return shipment.getId();
            }
        }
        return null;
    }

    private Optional<KioscoStockEntity> resolveStockForShipmentLine(
            Long locationId,
            Long productId,
            Long colorId
    ) {
        Optional<KioscoStockEntity> stockOpt = kioscoStockRepository.findByLocationIdAndProductIdAndColorId(
                locationId, productId, colorId);
        if (stockOpt.isPresent() || colorId == null) {
            return stockOpt;
        }
        return kioscoStockRepository.findByLocationIdAndProductIdAndColorId(locationId, productId, null);
    }

    private List<KioscoMovementEntity> findShipmentEntradaMovementsFallback(
            Long locationId,
            Long shipmentId,
            Long productId,
            Long colorId,
            ProductShipmentEntity shipment,
            String lineRef,
            boolean mergeAllProductShipmentEntradas
    ) {
        List<KioscoMovementEntity> byProduct = kioscoMovementRepository.findShipmentEntradaMovementsByProduct(
                locationId, shipmentId, productId, colorId);
        if (!byProduct.isEmpty()) {
            return mergeAllProductShipmentEntradas
                    ? byProduct
                    : filterEntradasForShipmentLine(byProduct, lineRef, true);
        }
        byProduct = kioscoMovementRepository.findShipmentEntradaMovementsByProductAnyColor(
                locationId, shipmentId, productId);
        if (!byProduct.isEmpty()) {
            return mergeAllProductShipmentEntradas
                    ? byProduct
                    : filterEntradasForShipmentLine(byProduct, lineRef, true);
        }
        String shipmentToken = shipment != null && shipment.getShipmentNumber() != null
                ? shipment.getShipmentNumber().trim() : "";
        String lineReasonKey = lineRef != null && !lineRef.isBlank()
                ? KioscoInventoryService.shipmentReceiptLineReason(lineRef) : "";
        List<KioscoMovementEntity> loose = kioscoMovementRepository.findShipmentEntradaMovementsByProductLoose(
                locationId,
                shipmentId,
                productId,
                colorId,
                shipmentToken,
                lineRef,
                lineReasonKey);
        return mergeAllProductShipmentEntradas
                ? loose
                : filterEntradasForShipmentLine(loose, lineRef, true);
    }

    private String resolveProductLabel(Long productId) {
        if (productId == null) {
            return "Producto";
        }
        return productRepository.findById(productId)
                .map(p -> {
                    if (p.getCode() != null && !p.getCode().isBlank()) {
                        return p.getCode().trim();
                    }
                    if (p.getName() != null && !p.getName().isBlank()) {
                        return p.getName().trim();
                    }
                    return "producto#" + productId;
                })
                .orElse("producto#" + productId);
    }

    private List<KioscoMovementEntity> filterEntradasForShipmentLine(
            List<KioscoMovementEntity> movements,
            String lineRef
    ) {
        return filterEntradasForShipmentLine(movements, lineRef, false);
    }

    private List<KioscoMovementEntity> filterEntradasForShipmentLine(
            List<KioscoMovementEntity> movements,
            String lineRef,
            boolean strictLineOnly
    ) {
        if (movements == null || movements.isEmpty()) {
            return List.of();
        }
        if (lineRef == null || lineRef.isBlank()) {
            return strictLineOnly ? List.of() : movements;
        }
        List<KioscoMovementEntity> matches = movements.stream()
                .filter(m -> KioscoInventoryService.reasonContainsShipmentReceiptLine(m.getReason(), lineRef))
                .toList();
        if (strictLineOnly) {
            return matches;
        }
        // Si hay ENTRADAs sin etiqueta de línea mezcladas con la línea, no ocultarlas al cuadrar.
        if (matches.isEmpty() || matches.size() < movements.size()) {
            return movements;
        }
        return matches;
    }

    private void trackAffectedStockIds(
            List<KioscoMovementEntity> movements,
            Long locationId,
            Long productId,
            Long colorId,
            Set<Long> affectedStockIds
    ) {
        if (movements != null) {
            movements.stream()
                    .map(KioscoMovementEntity::getKioscoStockId)
                    .filter(Objects::nonNull)
                    .forEach(affectedStockIds::add);
        }
        kioscoStockRepository.findByLocationIdAndProductIdAndColorId(locationId, productId, colorId)
                .ifPresent(stock -> affectedStockIds.add(stock.getId()));
    }

    private void applySingleShipmentKardexTransferIn(
            ProductShipmentEntity shipment,
            Long productId,
            Long colorId,
            String lineRef,
            BigDecimal qty,
            String sizeKeyForInventory,
            String description
    ) throws ResourceNotFoundException, BusinessException {
        BigDecimal before = productInventoryService
                .getInventoryByProductAndLocationAndColor(productId, shipment.getLocationId(), colorId)
                .getQuantity();
        productInventoryService.incrementInventory(
                productId,
                shipment.getLocationId(),
                colorId,
                qty,
                null,
                "SHIPMENT",
                shipment.getId(),
                shipment.getShipmentNumber(),
                description,
                sizeKeyForInventory);
        BigDecimal after = productInventoryService
                .getInventoryByProductAndLocationAndColor(productId, shipment.getLocationId(), colorId)
                .getQuantity();
        productInventoryService.recordProductMovementIfAbsent(
                productId,
                shipment.getLocationId(),
                colorId,
                "TRANSFER_IN",
                qty,
                before,
                after,
                null,
                "SHIPMENT",
                shipment.getId(),
                lineRef,
                description);
    }

    private void removeShipmentKardexRows(
            List<ProductInventoryKardex> kardexRows,
            Long productId,
            Long locationId,
            Long colorId
    ) throws ResourceNotFoundException, BusinessException {
        if (kardexRows == null || kardexRows.isEmpty()) {
            return;
        }
        for (ProductInventoryKardex row : kardexRows) {
            BigDecimal qty = row.getQuantity() != null ? row.getQuantity() : BigDecimal.ZERO;
            if (qty.compareTo(BigDecimal.ZERO) > 0) {
                productInventoryService.decrementInventory(
                        productId,
                        locationId,
                        colorId,
                        qty,
                        "SHIPMENT",
                        row.getReferenceId(),
                        row.getReferenceNumber(),
                        "Recepcion de envio en kiosko",
                        null);
            }
            productInventoryKardexRepository.delete(row);
        }
    }

    @Transactional(readOnly = true)
    public ShipmentReceiptInventoryAuditResponse auditDeliveredShipmentReceiptInventory(Long shipmentId)
            throws ResourceNotFoundException, BusinessException {
        ProductShipmentEntity shipment = shipmentRepository.findById(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Shipment", shipmentId));
        if (shipment.getLocationId() == null) {
            throw new BusinessException("El envío no tiene kiosko destino.");
        }
        List<ShipmentReceiptInventoryAuditResponse.AuditLine> lines = new ArrayList<>();
        List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentId(shipmentId);
        for (ProductShipmentDetailEntity detail : details) {
            if (detail == null || detail.getProductId() == null) {
                continue;
            }
            BigDecimal qtyExpected = resolveShipmentLineQuantity(detail);
            if (qtyExpected.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            ProductEntity product = productRepository.findById(detail.getProductId()).orElse(null);
            String lineRef = shipmentReceiptLineReference(shipment, detail);
            lines.add(ShipmentReceiptInventoryAuditResponse.AuditLine.builder()
                    .lineType("PRODUCT")
                    .productId(detail.getProductId())
                    .productCode(product != null ? product.getCode() : null)
                    .productName(product != null ? product.getName() : null)
                    .qtyExpected(qtyExpected)
                    .kioscoStockQty(resolveKioscoStockQty(
                            shipment.getLocationId(), detail.getProductId(), detail.getColorId()))
                    .movementApplied(kioscoInventoryService.hasShipmentReceiptLineApplied(
                            shipment.getLocationId(), shipment.getId(), lineRef))
                    .lineRef(lineRef)
                    .build());
        }
        for (ProductShipmentResponse.PackingItemResponse item : parsePackingItems(shipment.getPackingItems())) {
            if (item == null || item.getMaterialId() == null || item.getQuantity() == null) {
                continue;
            }
            if (item.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            MaterialEntity material = materialRepository.findById(item.getMaterialId()).orElse(null);
            Optional<ProductEntity> productOpt = resolvePackagingProductFromMaterial(item.getMaterialId());
            ProductEntity product = productOpt.orElse(null);
            String lineRef = shipmentPackingLineReference(shipment, item.getMaterialId());
            lines.add(ShipmentReceiptInventoryAuditResponse.AuditLine.builder()
                    .lineType("PACKING")
                    .productId(product != null ? product.getId() : null)
                    .productCode(product != null ? product.getCode() : null)
                    .productName(product != null ? product.getName() : null)
                    .materialId(item.getMaterialId())
                    .materialSku(material != null ? material.getSku() : null)
                    .qtyExpected(item.getQuantity())
                    .kioscoStockQty(product != null
                            ? resolveKioscoStockQty(shipment.getLocationId(), product.getId(), null)
                            : 0)
                    .movementApplied(kioscoInventoryService.hasShipmentReceiptLineApplied(
                            shipment.getLocationId(), shipment.getId(), lineRef))
                    .lineRef(lineRef)
                    .build());
        }
        return ShipmentReceiptInventoryAuditResponse.builder()
                .shipmentId(shipmentId)
                .shipmentNumber(shipment.getShipmentNumber())
                .locationId(shipment.getLocationId())
                .lines(lines)
                .build();
    }

    private int resolveKioscoStockQty(Long locationId, Long productId, Long colorId) {
        if (locationId == null || productId == null) {
            return 0;
        }
        return kioscoStockRepository.findByLocationIdAndProductIdAndColorId(locationId, productId, colorId)
                .map(s -> s.getCurrentStock() != null ? s.getCurrentStock() : 0)
                .orElse(0);
    }

    private BigDecimal resolveShipmentLineQuantity(ProductShipmentDetailEntity detail) {
        if (detail.getQuantityReceived() != null) {
            return detail.getQuantityReceived();
        }
        return detail.getQuantity() != null ? detail.getQuantity() : BigDecimal.ZERO;
    }

    private boolean repairShipmentProductLineIfMissing(
            ProductShipmentEntity shipment,
            ProductShipmentDetailEntity detail,
            BigDecimal qtyExpected,
            boolean force) throws ResourceNotFoundException, BusinessException {
        String lineRef = shipmentReceiptLineReference(shipment, detail);
        boolean movementApplied = kioscoInventoryService.hasShipmentReceiptLineApplied(
                shipment.getLocationId(), shipment.getId(), lineRef);
        if (movementApplied) {
            if (!force) {
                return false;
            }
            int currentStock = resolveKioscoStockQty(
                    shipment.getLocationId(), detail.getProductId(), detail.getColorId());
            if (currentStock >= qtyExpected.intValue()) {
                return false;
            }
            // Never create a second ENTRADA with the same lineRef; top up via AJUSTE.
            applyKioscoReceiptForceRepairAjuste(shipment, detail, qtyExpected.intValue(), lineRef);
            return true;
        }
        boolean kardexApplied = productInventoryService.hasProductKardexMovement(
                "SHIPMENT", shipment.getId(), "TRANSFER_IN",
                detail.getProductId(), shipment.getLocationId(), detail.getColorId(), lineRef);
        if (kardexApplied) {
            applyKioscoReceiptLineOnly(shipment, detail, qtyExpected, lineRef);
            return true;
        }
        applyReceiptInventoryForDetail(shipment, detail, qtyExpected, lineRef);
        return true;
    }

    private void applyKioscoReceiptLineOnly(
            ProductShipmentEntity shipment,
            ProductShipmentDetailEntity detail,
            BigDecimal qtyExpected,
            String lineRef) throws BusinessException, ResourceNotFoundException {
        if (kioscoInventoryService.hasShipmentReceiptLineApplied(
                shipment.getLocationId(), shipment.getId(), lineRef)) {
            return;
        }
        String sizeKey = detail.getSizeLabel() != null ? detail.getSizeLabel().trim() : "";
        String sizeKeyForInventory = sizeKey.isEmpty() ? null : sizeKey;
        kioscoInventoryService.registrarEntradaDesdeIntegracion(
                shipment.getLocationId(),
                detail.getProductId(),
                detail.getColorId(),
                qtyExpected,
                shipment.getId(),
                securityUtil.getCurrentUserId(),
                sizeKeyForInventory,
                lineRef,
                detail.getHardwareCondition());
    }

    private void applyKioscoReceiptForceRepairAjuste(
            ProductShipmentEntity shipment,
            ProductShipmentDetailEntity detail,
            int targetStock,
            String lineRef) throws BusinessException, ResourceNotFoundException {
        String reason = "Reparación recepción envío · "
                + KioscoInventoryService.shipmentReceiptLineReason(lineRef)
                + "#REPAIR";
        kioscoInventoryService.registrarAjuste(
                shipment.getLocationId(),
                detail.getProductId(),
                detail.getColorId(),
                targetStock,
                null,
                reason,
                securityUtil.getCurrentUserId(),
                detail.getHardwareCondition());
    }

    private void applyReceiptInventoryForDetail(
            ProductShipmentEntity shipment,
            ProductShipmentDetailEntity detail,
            BigDecimal qtyReceived) throws ResourceNotFoundException, BusinessException {
        applyReceiptInventoryForDetail(
                shipment, detail, qtyReceived, shipmentReceiptLineReference(shipment, detail));
    }

    private void applyReceiptInventoryForDetail(
            ProductShipmentEntity shipment,
            ProductShipmentDetailEntity detail,
            BigDecimal qtyReceived,
            String lineRef) throws ResourceNotFoundException, BusinessException {
        boolean kioscoApplied = kioscoInventoryService.hasShipmentReceiptLineApplied(
                shipment.getLocationId(), shipment.getId(), lineRef);
        if (kioscoApplied) {
            return;
        }

        String sizeKey = detail.getSizeLabel() != null ? detail.getSizeLabel().trim() : "";
        String sizeKeyForInventory = sizeKey.isEmpty() ? null : sizeKey;
        kioscoInventoryService.registrarEntradaDesdeIntegracion(
                shipment.getLocationId(),
                detail.getProductId(),
                detail.getColorId(),
                qtyReceived,
                shipment.getId(),
                securityUtil.getCurrentUserId(),
                sizeKeyForInventory,
                lineRef,
                detail.getHardwareCondition());
    }

    private void applyReceiptPackingItemsToKioskStock(
            ProductShipmentEntity shipment,
            List<ProductShipmentDetailEntity> details) throws ResourceNotFoundException, BusinessException {
        Set<Long> receivedProductIds = new HashSet<>();
        if (details != null) {
            for (ProductShipmentDetailEntity detail : details) {
                if (detail == null || detail.getProductId() == null) {
                    continue;
                }
                BigDecimal qtyReceived = detail.getQuantityReceived() != null
                        ? detail.getQuantityReceived()
                        : (detail.getQuantity() != null ? detail.getQuantity() : BigDecimal.ZERO);
                if (qtyReceived.compareTo(BigDecimal.ZERO) > 0) {
                    receivedProductIds.add(detail.getProductId());
                }
            }
        }

        for (ProductShipmentResponse.PackingItemResponse item : parsePackingItems(shipment.getPackingItems())) {
            if (item == null || item.getMaterialId() == null || item.getQuantity() == null) {
                continue;
            }
            if (item.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            ProductEntity product = ensurePackagingProductFromMaterial(item.getMaterialId())
                    .orElseThrow(() -> new BusinessException(
                            "No se pudo registrar el empaque SUM- en catálogo kiosko (materialId="
                                    + item.getMaterialId()
                                    + "). Verifique que el material tenga SKU SUM- válido."));
            if (receivedProductIds.contains(product.getId())) {
                continue;
            }
            applyReceiptInventoryForPackagingProduct(shipment, product, item.getQuantity(), item.getMaterialId());
        }
    }

    private int repairDeliveredShipmentPackingInventory(
            ProductShipmentEntity shipment,
            List<ProductShipmentDetailEntity> details,
            boolean force,
            List<String> warnings) throws ResourceNotFoundException, BusinessException {
        List<ProductShipmentResponse.PackingItemResponse> packingItems = parsePackingItems(shipment.getPackingItems());
        if (packingItems.isEmpty()) {
            return 0;
        }

        Set<Long> receivedProductIds = new HashSet<>();
        if (details != null) {
            for (ProductShipmentDetailEntity detail : details) {
                if (detail == null || detail.getProductId() == null) {
                    continue;
                }
                BigDecimal qtyExpected = resolveShipmentLineQuantity(detail);
                if (qtyExpected.compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                String lineRef = shipmentReceiptLineReference(shipment, detail);
                if (kioscoInventoryService.hasShipmentReceiptLineApplied(
                        shipment.getLocationId(), shipment.getId(), lineRef)) {
                    receivedProductIds.add(detail.getProductId());
                }
            }
        }

        int repaired = 0;
        for (ProductShipmentResponse.PackingItemResponse item : packingItems) {
            if (item == null || item.getMaterialId() == null || item.getQuantity() == null) {
                continue;
            }
            if (item.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            MaterialEntity material = materialRepository.findById(item.getMaterialId()).orElse(null);
            String materialSku = material != null && material.getSku() != null
                    ? material.getSku().trim() : ("material#" + item.getMaterialId());
            Optional<ProductEntity> productOpt = ensurePackagingProductFromMaterial(item.getMaterialId());
            if (productOpt.isEmpty()) {
                warnings.add("Empaque SUM- " + materialSku
                        + ": material inválido o SKU sin prefijo SUM-; no se cargó al kiosko.");
                continue;
            }
            ProductEntity product = productOpt.get();
            if (receivedProductIds.contains(product.getId())) {
                continue;
            }
            String lineRef = shipmentPackingLineReference(shipment, item.getMaterialId());
            boolean movementApplied = kioscoInventoryService.hasShipmentReceiptLineApplied(
                    shipment.getLocationId(), shipment.getId(), lineRef);
            if (movementApplied) {
                if (!force) {
                    int currentStock = resolveKioscoStockQty(
                            shipment.getLocationId(), product.getId(), null);
                    if (currentStock < item.getQuantity().intValue()) {
                        warnings.add("Empaque SUM- " + materialSku
                                + ": movimiento registrado pero stock kiosco (" + currentStock
                                + ") es menor al esperado (" + item.getQuantity().intValue()
                                + "). Use sincronización forzada si tiene permiso de administrador.");
                    }
                    continue;
                }
                int currentStock = resolveKioscoStockQty(
                        shipment.getLocationId(), product.getId(), null);
                if (currentStock >= item.getQuantity().intValue()) {
                    continue;
                }
                // Never create a second ENTRADA with the same packing lineRef; top up via AJUSTE.
                String repairReason = "Reparación recepción empaque · "
                        + KioscoInventoryService.shipmentReceiptLineReason(lineRef)
                        + "#REPAIR";
                kioscoInventoryService.registrarAjuste(
                        shipment.getLocationId(),
                        product.getId(),
                        null,
                        item.getQuantity().intValue(),
                        null,
                        repairReason,
                        securityUtil.getCurrentUserId(),
                        null);
                repaired++;
                continue;
            }
            applyReceiptInventoryForPackagingProduct(shipment, product, item.getQuantity(), item.getMaterialId());
            repaired++;
        }
        return repaired;
    }

    private void applyReceiptInventoryForPackagingProduct(
            ProductShipmentEntity shipment,
            ProductEntity product,
            BigDecimal qtyReceived,
            Long materialId) throws ResourceNotFoundException, BusinessException {
        String lineRef = shipmentPackingLineReference(shipment, materialId);
        boolean kioscoApplied = kioscoInventoryService.hasShipmentReceiptLineApplied(
                shipment.getLocationId(), shipment.getId(), lineRef);
        if (kioscoApplied) {
            return;
        }

        kioscoInventoryService.registrarEntradaDesdeIntegracion(
                shipment.getLocationId(),
                product.getId(),
                null,
                qtyReceived,
                shipment.getId(),
                securityUtil.getCurrentUserId(),
                null,
                lineRef);
    }

    private Optional<ProductEntity> resolvePackagingProductFromMaterial(Long materialId) {
        if (materialId == null) {
            return Optional.empty();
        }
        MaterialEntity material = materialRepository.findById(materialId).orElse(null);
        if (material == null || material.getSku() == null || material.getSku().isBlank()) {
            return Optional.empty();
        }
        String sku = material.getSku().trim();
        Optional<ProductEntity> product = productRepository.findByCode(sku);
        if (product.isEmpty()) {
            product = productRepository.findByCode(sku.toUpperCase(Locale.ROOT));
        }
        return product;
    }

    /**
     * El stock kiosko y POS usan filas de producto con código SUM-.
     * Los empaques viven como materiales; si no hay producto homólogo, se crea uno ligero
     * (precio 0 — el encargado lo configura después en catálogo o inventario kiosko).
     */
    private Optional<ProductEntity> ensurePackagingProductFromMaterial(Long materialId) {
        Optional<ProductEntity> existing = resolvePackagingProductFromMaterial(materialId);
        if (existing.isPresent()) {
            return existing;
        }
        if (materialId == null) {
            return Optional.empty();
        }
        MaterialEntity material = materialRepository.findById(materialId).orElse(null);
        if (material == null || material.getSku() == null || material.getSku().isBlank()) {
            return Optional.empty();
        }
        String sku = material.getSku().trim();
        if (!ProductCinchoType.isPackagingProductCode(sku)) {
            return Optional.empty();
        }
        String name = material.getName() != null && !material.getName().isBlank()
                ? material.getName().trim()
                : sku;
        Long userId = securityUtil.getCurrentUserId();
        try {
            ProductEntity created = ProductEntity.builder()
                    .code(sku)
                    .name(name)
                    .status("ACTIVE")
                    .salePrice(BigDecimal.ZERO)
                    .discountedPrice(BigDecimal.ZERO)
                    .sellerPrice(BigDecimal.ZERO)
                    .requiresMaterials(false)
                    .createdBy(userId)
                    .updatedBy(userId)
                    .build();
            return Optional.of(productRepository.save(created));
        } catch (DataIntegrityViolationException ex) {
            return resolvePackagingProductFromMaterial(materialId);
        }
    }

    private String shipmentPackingLineReference(ProductShipmentEntity shipment, Long materialId) {
        String number = shipment.getShipmentNumber() != null ? shipment.getShipmentNumber().trim() : "ENV";
        return number + "#P" + materialId;
    }

    private String shipmentReceiptLineReference(ProductShipmentEntity shipment, ProductShipmentDetailEntity detail) {
        String number = shipment.getShipmentNumber() != null ? shipment.getShipmentNumber().trim() : "ENV";
        return number + "#L" + detail.getId();
    }

    private String receiptProductColorKey(Long productId, Long colorId) {
        return productId + ":" + (colorId != null ? colorId : "null");
    }

    /**
     * Envíos OPV Luis Felipe para despacho móvil. Solo lectura.
     * Con {@code productionOrderId} se usa el tope 200 para no truncar la orden del QR.
     */
    @Transactional(readOnly = true)
    public List<ProductShipmentResponse> getLfDispatchShipments(
            String status, String q, Long productionOrderId, Integer limit) {
        String normalizedStatus = (status == null || status.isBlank()) ? "CONFIRMED" : status.trim();
        String query = q == null ? "" : q.trim();
        int requested = limit == null
                ? LF_DISPATCH_DEFAULT_LIMIT
                : Math.min(Math.max(limit, 1), LF_DISPATCH_MAX_LIMIT);
        int max = productionOrderId != null ? LF_DISPATCH_MAX_LIMIT : requested;

        List<ProductShipmentEntity> shipments = new ArrayList<>(shipmentRepository.findLfDispatchShipments(
                normalizedStatus,
                query,
                productionOrderId,
                PageRequest.of(0, LF_DISPATCH_MAX_LIMIT)));

        Map<Long, ProductionOrderEntity> ordersById = loadById(
                collectIds(shipments, ProductShipmentEntity::getProductionOrderId),
                productionOrderRepository::findAllById,
                ProductionOrderEntity::getId);
        shipments.removeIf(s -> {
            ProductionOrderEntity po = ordersById.get(s.getProductionOrderId());
            return po == null
                    || po.getCode() == null
                    || po.getCode().isBlank()
                    || !ProductionOrderCodeService.normalizeForSellerMatch(po.getSellerName()).contains("LUIS FELIPE");
        });

        Set<Long> cinchoShipmentIds = findShipmentIdsWithCinchoLines(shipments);
        if (!cinchoShipmentIds.isEmpty()) {
            shipments.removeIf(s -> cinchoShipmentIds.contains(s.getId()));
        }
        if (shipments.size() > max) {
            shipments = new ArrayList<>(shipments.subList(0, max));
        }

        List<ProductShipmentResponse> responses = toShipmentResponses(shipments);
        responses.removeIf(r -> r.getProductionOrderCode() == null || r.getProductionOrderCode().isBlank());
        return responses;
    }

    /** Excluye el envío entero si alguna línea es cincho; no se recortan líneas del DTO. */
    private Set<Long> findShipmentIdsWithCinchoLines(Collection<ProductShipmentEntity> shipments) {
        Set<Long> shipmentIds = collectIds(shipments, ProductShipmentEntity::getId);
        if (shipmentIds.isEmpty()) {
            return Set.of();
        }
        List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentIdIn(shipmentIds);
        Set<Long> productIds = details.stream()
                .map(ProductShipmentDetailEntity::getProductId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, ProductEntity> productsById = loadById(productIds, productRepository::findAllById, ProductEntity::getId);
        Set<Long> cinchoShipmentIds = new HashSet<>();
        for (ProductShipmentDetailEntity detail : details) {
            if (CinchoProductUtils.isCinchoLineForProduction(productsById.get(detail.getProductId()))) {
                cinchoShipmentIds.add(detail.getShipmentId());
            }
        }
        return cinchoShipmentIds;
    }

    /**
     * Obtiene envíos por estado
     */
    public List<ProductShipmentResponse> getShipmentsByStatus(String status) {
        if (status == null || status.isBlank()) {
            return List.of();
        }
        String normalizedStatus = status.trim();
        return toShipmentResponses(shipmentRepository.findByStatusIgnoreCase(normalizedStatus));
    }

    /**
     * Obtiene envíos en tránsito (SENT).
     * Con {@code kioskLocationId} solo devuelve envíos de esa ubicación (POS kiosko).
     * Sin parámetro: admin ve todos; encargada ve sus kioskos asignados (pantalla distribución).
     */
    public List<ProductShipmentResponse> getShipmentsInTransit(Long kioskLocationId) throws BusinessException {
        return toShipmentResponses(findShipmentsInTransitEntities(kioskLocationId));
    }

    /**
     * Pendientes de recepción de un kiosko en una sola consulta: envíos en tránsito (SENT) más los ya
     * entregados con líneas aún por recibir (quantity_received &lt; quantity), en ese orden.
     */
    public List<ProductShipmentResponse> getShipmentsPendingReceipt(Long kioskLocationId) throws BusinessException {
        if (kioskLocationId == null) {
            throw new BusinessException("Indica el kiosko para consultar las recepciones pendientes.");
        }
        assertMayAccessKioskLocation(kioskLocationId, resolveReceiptLocationScope());
        List<ProductShipmentEntity> pending = new ArrayList<>(
                shipmentRepository.findByStatusIgnoreCaseAndLocationId("SENT", kioskLocationId));
        pending.addAll(shipmentRepository.findDeliveredWithPendingLinesByLocationId(kioskLocationId));
        return toShipmentResponses(pending);
    }

    /** Tope de envíos por consulta de la pestaña «Envíos» de un kiosko. */
    private static final int KIOSK_SHIPMENTS_MAX = 500;
    /** Ventana por defecto cuando no se indica rango: últimos 90 días. */
    private static final int KIOSK_SHIPMENTS_DEFAULT_DAYS = 90;

    /**
     * Todos los envíos de un kiosko (cualquier estado) en un rango de fechas, para consultarlos o imprimirlos.
     * Admin ve cualquier kiosko; encargada solo los suyos y supervisora los que supervisa. Sin
     * {@code from}/{@code to}: últimos 90 días.
     */
    public List<ProductShipmentResponse> getShipmentsByKiosk(Long kioskLocationId, LocalDate from, LocalDate to)
            throws BusinessException {
        if (kioskLocationId == null) {
            throw new BusinessException("Indica el kiosko para consultar sus envíos.");
        }
        Set<Long> viewScope = resolveShipmentViewScope();
        if (viewScope != null && !viewScope.contains(kioskLocationId)) {
            throw new BusinessException("No tienes acceso para ver los envíos de este kiosko.");
        }
        LocalDate end = to != null ? to : LocalDate.now();
        LocalDate start = from != null ? from : end.minusDays(KIOSK_SHIPMENTS_DEFAULT_DAYS);
        if (start.isAfter(end)) {
            throw new BusinessException("La fecha inicial no puede ser posterior a la final.");
        }
        return toShipmentResponses(shipmentRepository.findByLocationIdAndShipmentDateRange(
                kioskLocationId,
                start.atStartOfDay(),
                end.plusDays(1).atStartOfDay(),
                org.springframework.data.domain.PageRequest.of(0, KIOSK_SHIPMENTS_MAX)));
    }

    /**
     * Kioscos cuyos envíos puede consultar (solo lectura): los que tiene como encargada más los que supervisa.
     * null = sin filtro (admin). No aplica a confirmar recepciones, que sigue siendo solo de la encargada.
     */
    private Set<Long> resolveShipmentViewScope() throws BusinessException {
        Long userId = securityUtil.getCurrentUserId();
        if (userId == null) {
            throw new BusinessException("No se pudo identificar el usuario autenticado.");
        }
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> new BusinessException("No se encontró el usuario autenticado."));
        if (isAdminUser(user)) {
            return null;
        }
        Set<Long> scope = new HashSet<>();
        List<LocationEntity> assigned = locationRepository.findByEncargadoIdOrderByNameAsc(userId);
        if (assigned != null) {
            assigned.stream().map(LocationEntity::getId).filter(id -> id != null && id > 0).forEach(scope::add);
        }
        kioskSupervisorAssignmentReader.supervisors().stream()
                .filter(s -> userId.equals(s.userId()))
                .forEach(s -> scope.addAll(s.kioskLocationIds()));
        if (scope.isEmpty()) {
            throw new BusinessException("Tu usuario no tiene kioscos asignados para consultar envíos.");
        }
        return scope;
    }

    public long countShipmentsInTransit(Long kioskLocationId) throws BusinessException {
        Set<Long> scopedLocationIds = resolveReceiptLocationScope();
        if (kioskLocationId != null) {
            assertMayAccessKioskLocation(kioskLocationId, scopedLocationIds);
            return shipmentRepository.countByStatusIgnoreCaseAndLocationId("SENT", kioskLocationId);
        }
        if (scopedLocationIds == null) {
            return shipmentRepository.findByStatusIgnoreCase("SENT").size();
        }
        if (scopedLocationIds.isEmpty()) {
            return 0L;
        }
        return shipmentRepository.countByStatusIgnoreCaseAndLocationIdIn("SENT", scopedLocationIds);
    }

    private List<ProductShipmentEntity> findShipmentsInTransitEntities(Long kioskLocationId) throws BusinessException {
        Set<Long> scopedLocationIds = resolveReceiptLocationScope();
        if (kioskLocationId != null) {
            assertMayAccessKioskLocation(kioskLocationId, scopedLocationIds);
            return shipmentRepository.findByStatusIgnoreCaseAndLocationId("SENT", kioskLocationId);
        }
        if (scopedLocationIds == null) {
            return shipmentRepository.findByStatusIgnoreCase("SENT");
        }
        if (scopedLocationIds.isEmpty()) {
            return List.of();
        }
        return shipmentRepository.findByStatusIgnoreCaseAndLocationIdIn("SENT", scopedLocationIds);
    }

    private boolean matchesReceiptLocationScope(Long shipmentLocationId, Set<Long> filterLocationIds) {
        if (filterLocationIds == null) {
            return true;
        }
        if (shipmentLocationId == null) {
            return false;
        }
        return filterLocationIds.stream().anyMatch(id -> java.util.Objects.equals(id, shipmentLocationId));
    }

    private void assertMayAccessKioskLocation(Long kioskLocationId, Set<Long> scopedLocationIds)
            throws BusinessException {
        if (scopedLocationIds == null) {
            return;
        }
        if (kioskLocationId == null
                || scopedLocationIds.stream().noneMatch(id -> java.util.Objects.equals(id, kioskLocationId))) {
            throw new BusinessException("No tienes acceso para ver recepciones de este kiosko.");
        }
    }

    private void assertMayConfirmReceiptForLocation(Long locationId) throws BusinessException {
        Set<Long> scopedLocationIds = resolveReceiptLocationScope();
        assertMayAccessKioskLocation(locationId, scopedLocationIds);
    }

    /**
     * null = sin filtro (admin); conjunto vacío = sin kioskos asignados.
     */
    private Set<Long> resolveReceiptLocationScope() throws BusinessException {
        Long userId = securityUtil.getCurrentUserId();
        if (userId == null) {
            throw new BusinessException("No se pudo identificar el usuario autenticado.");
        }
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> new BusinessException("No se encontró el usuario autenticado."));
        if (isAdminUser(user)) {
            return null;
        }
        List<LocationEntity> assigned = locationRepository.findByEncargadoIdOrderByNameAsc(userId);
        if (assigned == null || assigned.isEmpty()) {
            throw new BusinessException("Tu usuario no tiene kiosko asignado para confirmar recepciones.");
        }
        return assigned.stream()
                .map(LocationEntity::getId)
                .filter(id -> id != null && id > 0)
                .collect(Collectors.toCollection(HashSet::new));
    }

    private boolean isAdminUser(UserEntity user) {
        if (user == null || user.getRoles() == null) {
            return false;
        }
        return user.getRoles().stream()
                .filter(role -> role != null && role.getName() != null)
                .map(role -> role.getName().trim().toUpperCase(Locale.ROOT))
                .anyMatch(name -> name.contains("ADMIN"));
    }

    private static String safeTrim(String value) {
        return value == null ? "" : value.trim();
    }

    // ========== HELPER METHODS ==========

    /**
     * Genera número de distribución automáticamente basado en el ID secuencial
     */
    private String generateDistributionNumber() {
        // Formato: DIST-YYYYMMDD-001. El correlativo final es global: el mayor en uso + 1 (antes era count()+1, que
        // chocaba con el índice único cuando se había borrado alguna distribución).
        String prefix = "DIST";
        String dateStr = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        long next = nextDistributionSequence(distributionRepository.findAllDistributionNumbers());
        String candidate = String.format("%s-%s-%03d", prefix, dateStr, next);
        while (distributionRepository.existsByDistributionNumber(candidate)) {
            next++;
            candidate = String.format("%s-%s-%03d", prefix, dateStr, next);
        }
        return candidate;
    }

    /** Mayor correlativo final de los números DIST-YYYYMMDD-NNN existentes, más uno. */
    static long nextDistributionSequence(Collection<String> existingNumbers) {
        long max = 0;
        if (existingNumbers != null) {
            for (String number : existingNumbers) {
                if (number == null) {
                    continue;
                }
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("^DIST-\\d{8}-(\\d+)$")
                        .matcher(number.trim().toUpperCase(Locale.ROOT));
                if (m.matches()) {
                    try {
                        max = Math.max(max, Long.parseLong(m.group(1)));
                    } catch (NumberFormatException ignored) {
                        // número fuera de rango: no cuenta
                    }
                }
            }
        }
        return max + 1;
    }

    /**
     * Número de envío para constancia OPI sin kiosko: ENVI-nnnnn (mismo correlativo que en la OP).
     */
    private String generateShipmentNumberForOpiDocument(ProductionOrderEntity order) {
        rotateVendorShipmentNumberIfTaken(order);
        opiVendorShipmentNumberService.assignIfMissing(order);
        productionOrderRepository.save(order);
        String v = order.getVendorShipmentNumber();
        if (v != null && !v.isBlank() && !shipmentRepository.existsByShipmentNumber(v.trim())) {
            return v.trim();
        }
        String next = opiVendorShipmentNumberService.nextNumber();
        order.setVendorShipmentNumber(next);
        productionOrderRepository.save(order);
        return next;
    }

    /**
     * Genera número de envío automáticamente
     */
    private String generateShipmentNumber(LocationEntity location) {
        String kioskCode = String.valueOf(location.getCode() == null ? "" : location.getCode()).trim();
        if (kioskCode.isEmpty()) {
            kioskCode = "KIOSKO_" + location.getId();
        }
        kioskCode = kioskCode.replaceAll("[^A-Za-z0-9_-]", "_").toUpperCase();

        int maxSequence = shipmentRepository.findByLocationIdOrderByIdAsc(location.getId()).stream()
                .map(ProductShipmentEntity::getShipmentNumber)
                .mapToInt(this::extractTrailingSequence)
                .max()
                .orElse(0);
        int sequence = maxSequence + 1;
        return String.format("%s-ENV-%05d", kioskCode, sequence);
    }

    /**
     * Convierte entidad a DTO de respuesta
     */
    private ProductDistributionResponse toDistributionResponse(ProductDistributionEntity entity) {
        List<ProductShipmentEntity> shipments = shipmentRepository.findByDistributionId(entity.getId());
        
        // Órdenes de producción vinculadas (OPD generada desde la distribución, u OPK sugerida por una reposición).
        List<ProductionOrderEntity> linkedOrders = productionOrderRepository.findByDistributionIdOrderByIdAsc(entity.getId());
        Optional<ProductionOrderEntity> linkedOrder = linkedOrders.stream().findFirst();
        
        return ProductDistributionResponse.builder()
                .id(entity.getId())
                .distributionNumber(entity.getDistributionNumber())
                .distributionDate(entity.getDistributionDate())
                .status(entity.getStatus())
                .description(entity.getDescription())
                .origin(DistributionOrigin.normalize(entity.getOrigin()))
                .replenishmentWindowDays(entity.getReplenishmentWindowDays())
                .shipmentCount(shipments.size())
                .shipments(toShipmentResponses(shipments))
                .productionOrderId(linkedOrder.map(ProductionOrderEntity::getId).orElse(null))
                .productionOrderCode(linkedOrder.map(ProductionOrderEntity::getCode).orElse(null))
                .linkedProductionOrders(linkedOrders.stream()
                        .map(po -> ProductDistributionResponse.LinkedProductionOrder.builder()
                                .id(po.getId())
                                .code(po.getCode())
                                .orderType(po.getOrderType())
                                .status(po.getStatus())
                                .build())
                        .collect(Collectors.toList()))
                .createdAt(entity.getCreatedAt())
                .createdBy(entity.getCreatedBy())
                .createdByName(resolveUserDisplayName(
                        entity.getCreatedBy() != null ? entity.getCreatedBy() : entity.getUpdatedBy()))
                .updatedAt(entity.getUpdatedAt())
                .updatedBy(entity.getUpdatedBy())
                .build();
    }

    private String resolveUserDisplayName(Long userId) {
        if (userId == null) {
            return null;
        }
        return userRepository.findById(userId)
                .map(this::userDisplayName)
                .orElse(null);
    }

    private String userDisplayName(UserEntity user) {
        String first = user.getFirstName() != null ? user.getFirstName().trim() : "";
        String last = user.getLastName() != null ? user.getLastName().trim() : "";
        String full = (first + " " + last).trim();
        return full.isEmpty() ? user.getUsername() : full;
    }

    /**
     * Convierte entidad de envío a DTO de respuesta
     */
    private ProductShipmentResponse toShipmentResponse(ProductShipmentEntity entity) {
        return toShipmentResponses(List.of(entity)).get(0);
    }

    /**
     * Convierte varios envíos a DTO cargando detalles, productos, colores, categorías, ubicaciones,
     * distribuciones, órdenes, usuarios y materiales en consultas por lote (sin N+1 por envío/línea).
     */
    List<ProductShipmentResponse> toShipmentResponses(Collection<ProductShipmentEntity> entities) {
        if (entities == null || entities.isEmpty()) {
            return new ArrayList<>();
        }
        List<ProductShipmentEntity> shipments = new ArrayList<>(entities);

        Set<Long> shipmentIds = collectIds(shipments, ProductShipmentEntity::getId);
        Map<Long, List<ProductShipmentDetailEntity>> detailsByShipment = new HashMap<>();
        if (!shipmentIds.isEmpty()) {
            shipmentDetailRepository.findByShipmentIdIn(shipmentIds).stream()
                    .sorted(Comparator.comparing(ProductShipmentDetailEntity::getId,
                            Comparator.nullsLast(Comparator.naturalOrder())))
                    .forEach(d -> detailsByShipment.computeIfAbsent(d.getShipmentId(), k -> new ArrayList<>()).add(d));
        }

        Set<Long> productIds = new HashSet<>();
        Set<Long> colorIds = new HashSet<>();
        detailsByShipment.values().forEach(list -> list.forEach(d -> {
            if (d.getProductId() != null) productIds.add(d.getProductId());
            if (d.getColorId() != null) colorIds.add(d.getColorId());
        }));
        Map<Long, ProductEntity> productsById = loadById(productIds, productRepository::findAllById,
                ProductEntity::getId);
        Set<Long> categoryIds = productsById.values().stream()
                .map(ProductEntity::getCategoryId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, String> categoryNames = new HashMap<>();
        loadById(categoryIds, productCategoryRepository::findAllById, ProductCategoryEntity::getId)
                .forEach((id, c) -> categoryNames.put(id, c.getName()));
        Map<Long, String> colorNames = new HashMap<>();
        loadById(colorIds, colorRepository::findAllById, ColorEntity::getId)
                .forEach((id, c) -> colorNames.put(id, c.getName()));

        Map<Long, LocationEntity> locationsById = loadById(
                collectIds(shipments, ProductShipmentEntity::getLocationId),
                locationRepository::findAllById, LocationEntity::getId);
        Map<Long, ProductDistributionEntity> distributionsById = loadById(
                collectIds(shipments, ProductShipmentEntity::getDistributionId),
                distributionRepository::findAllById, ProductDistributionEntity::getId);
        Map<Long, ProductionOrderEntity> ordersById = loadById(
                collectIds(shipments, ProductShipmentEntity::getProductionOrderId),
                productionOrderRepository::findAllById, ProductionOrderEntity::getId);

        Set<Long> userIds = new HashSet<>();
        shipments.forEach(s -> {
            Long uid = s.getCreatedBy() != null ? s.getCreatedBy() : s.getUpdatedBy();
            if (uid != null) userIds.add(uid);
        });
        Map<Long, String> userNames = new HashMap<>();
        loadById(userIds, userRepository::findAllById, UserEntity::getId)
                .forEach((id, u) -> userNames.put(id, userDisplayName(u)));

        Map<Long, List<ProductShipmentRequest.PackingItemRequest>> rawPacking = new HashMap<>();
        Set<Long> materialIds = new HashSet<>();
        for (ProductShipmentEntity s : shipments) {
            List<ProductShipmentRequest.PackingItemRequest> items = readPackingItems(s.getPackingItems());
            if (s.getId() != null && !items.isEmpty()) {
                rawPacking.put(s.getId(), items);
                items.forEach(i -> materialIds.add(i.getMaterialId()));
            }
        }
        Map<Long, MaterialEntity> materialsById = loadById(materialIds, materialRepository::findAllById,
                MaterialEntity::getId);
        Map<String, String> brandByProductColor = loadBrandNamesByProductColor(
                collectIds(shipments, ProductShipmentEntity::getProductionOrderId));

        List<ProductShipmentResponse> result = new ArrayList<>(shipments.size());
        for (ProductShipmentEntity entity : shipments) {
            LocationEntity location = entity.getLocationId() == null ? null : locationsById.get(entity.getLocationId());
            ProductDistributionEntity distribution = entity.getDistributionId() == null
                    ? null
                    : distributionsById.get(entity.getDistributionId());
            ProductionOrderEntity linkedPo = entity.getProductionOrderId() == null
                    ? null
                    : ordersById.get(entity.getProductionOrderId());
            String locationName = location != null ? location.getName() : virtualDestinationForDirectShipment(linkedPo, entity);
            String locationCode = location != null ? location.getCode() : null;
            Long creatorId = entity.getCreatedBy() != null ? entity.getCreatedBy() : entity.getUpdatedBy();
            List<ProductShipmentDetailEntity> details = entity.getId() == null
                    ? List.of()
                    : detailsByShipment.getOrDefault(entity.getId(), List.of());
            List<ProductShipmentResponse.PackingItemResponse> packingItems = entity.getId() == null
                    ? List.of()
                    : rawPacking.getOrDefault(entity.getId(), List.of()).stream()
                            .map(item -> toPackingItemResponse(item, materialsById.get(item.getMaterialId())))
                            .collect(Collectors.toList());

            result.add(ProductShipmentResponse.builder()
                    .id(entity.getId())
                    .distributionId(entity.getDistributionId())
                    .distributionOrigin(distribution != null ? DistributionOrigin.normalize(distribution.getOrigin()) : null)
                    // Solo empaques SUM- no cuenta como envío directo: no descarga Devoluciones.
                    .directKioskShipment(isDirectKioskShipment(entity, distribution) && !details.isEmpty())
                    .withoutDistribution(entity.isWithoutDistribution())
                    .directSaleCustomerId(entity.getDirectSaleCustomerId())
                    .directSaleKind(entity.getDirectSaleKind())
                    .pendingProduction(isPendingProductionShipment(entity))
                    .productionOrderId(entity.getProductionOrderId())
                    .partialReleaseId(entity.getPartialReleaseId())
                    .productionOrderCode(linkedPo != null ? linkedPo.getCode() : null)
                    .distributionNumber(distribution != null ? distribution.getDistributionNumber() : null)
                    .shipmentNumber(entity.getShipmentNumber())
                    .locationId(entity.getLocationId())
                    .locationCode(locationCode)
                    .locationName(locationName)
                    .status(entity.getStatus())
                    .notes(entity.getNotes())
                    .packingItems(packingItems)
                    .shippingCost(entity.getShippingCost())
                    .sentAt(entity.getSentAt())
                    .sentBy(entity.getSentBy())
                    .receivedAt(entity.getReceivedAt())
                    .receivedBy(entity.getReceivedBy())
                    .receivedNotes(entity.getReceivedNotes())
                    .products(details.stream()
                            .map(d -> toShipmentDetailResponse(
                                    d, productsById, colorNames, categoryNames, brandByProductColor))
                            .collect(Collectors.toList()))
                    .createdAt(entity.getCreatedAt())
                    .createdBy(entity.getCreatedBy())
                    .createdByName(creatorId != null ? userNames.get(creatorId) : null)
                    .updatedAt(entity.getUpdatedAt())
                    .updatedBy(entity.getUpdatedBy())
                    .build());
        }
        return result;
    }

    private static Set<Long> collectIds(Collection<ProductShipmentEntity> shipments,
                                        java.util.function.Function<ProductShipmentEntity, Long> getter) {
        return shipments.stream().map(getter).filter(Objects::nonNull).collect(Collectors.toCollection(HashSet::new));
    }

    /** findAllById en una sola consulta; mapa vacío (sin consultar) si no hay ids. */
    private static <T> Map<Long, T> loadById(
            Set<Long> ids,
            java.util.function.Function<Set<Long>, ? extends Iterable<T>> loader,
            java.util.function.Function<T, Long> idGetter) {
        Map<Long, T> map = new HashMap<>();
        if (ids.isEmpty()) {
            return map;
        }
        loader.apply(ids).forEach(e -> map.put(idGetter.apply(e), e));
        return map;
    }

    private static final String PACKAGING_PRODUCT_CODE_PREFIX = "SUM";

    private boolean isPackagingProduct(Long productId) {
        if (productId == null) return false;
        ProductEntity product = productRepository.findById(productId).orElse(null);
        if (product == null) return false;
        String code = product.getCode() != null ? product.getCode().trim().toUpperCase() : "";
        return code.startsWith(PACKAGING_PRODUCT_CODE_PREFIX);
    }

    private String buildDispatchStockBreakdown(
            Long productId,
            Long colorId,
            String sizeLabel,
            List<LocationEntity> dispatchWarehouses) {
        List<String> parts = new ArrayList<>();
        for (LocationEntity loc : dispatchWarehouses) {
            if (loc == null) {
                continue;
            }
            BigDecimal qty = productInventoryService.getAvailableQuantity(productId, loc.getId(), colorId, sizeLabel);
            String label = loc.getName() != null && !loc.getName().isBlank() ? loc.getName() : loc.getCode();
            parts.add(label + " " + qty);
        }
        return String.join(", ", parts);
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

    /**
     * Convierte entidad de detalle a DTO de respuesta
     */
    private ProductShipmentDetailResponse toShipmentDetailResponse(
            ProductShipmentDetailEntity entity,
            Map<Long, ProductEntity> productsById,
            Map<Long, String> colorNames,
            Map<Long, String> categoryNames,
            Map<String, String> brandByProductColor) {
        ProductEntity product = entity.getProductId() == null ? null : productsById.get(entity.getProductId());
        String colorName = entity.getColorId() == null ? null : colorNames.get(entity.getColorId());
        Long categoryId = product != null ? product.getCategoryId() : null;
        String categoryName = categoryId == null ? null : categoryNames.get(categoryId);
        String brandName = brandByProductColor.get(receiptProductColorKey(entity.getProductId(), entity.getColorId()));
        if (brandName == null || brandName.isBlank()) {
            brandName = ProductBrandNames.normalize(entity.getHardwareCondition());
        }

        return ProductShipmentDetailResponse.builder()
                .id(entity.getId())
                .shipmentId(entity.getShipmentId())
                .productId(entity.getProductId())
                .productCode(product != null ? product.getCode() : null)
                .productName(product != null ? product.getName() : null)
                .productImageUrl(product != null ? product.getImageUrl() : null)
                .categoryId(categoryId)
                .categoryName(categoryName)
                .colorId(entity.getColorId())
                .colorName(colorName)
                .size(entity.getSizeLabel())
                .hardwareCondition(entity.getHardwareCondition())
                .brandName(brandName)
                .quantity(entity.getQuantity())
                .suggestedQuantity(entity.getSuggestedQuantity())
                .unitPrice(entity.getUnitPrice())
                .quantityReceived(entity.getQuantityReceived())
                .quantityDifference(entity.getQuantityDifference())
                .receivedLineNotes(entity.getReceivedLineNotes())
                .build();
    }

    private Map<String, String> loadBrandNamesByProductColor(Set<Long> productionOrderIds) {
        Map<String, String> brands = new HashMap<>();
        if (productionOrderIds == null || productionOrderIds.isEmpty()) {
            return brands;
        }
        for (ProductionOrderItemEntity item : productionOrderItemRepository.findByProductionOrderIdIn(productionOrderIds)) {
            if (item.getBrandName() == null || item.getBrandName().isBlank()) {
                continue;
            }
            brands.putIfAbsent(
                    receiptProductColorKey(item.getProductId(), item.getColorId()),
                    item.getBrandName().trim());
        }
        return brands;
    }

    private String resolveProductCategoryName(Long categoryId) {
        if (categoryId == null) {
            return null;
        }
        return productCategoryRepository.findById(categoryId)
                .map(ProductCategoryEntity::getName)
                .orElse(null);
    }

    private String normalizeSize(String size) {
        return CinchoSizeKeys.normalize(size);
    }

    private void assertShipmentDetailsHaveCinchoSize(Long shipmentId) throws BusinessException {
        for (ProductShipmentDetailEntity detail : shipmentDetailRepository.findByShipmentId(shipmentId)) {
            if (detail.getProductId() == null || isPackagingProduct(detail.getProductId())) {
                continue;
            }
            ProductEntity product = productRepository.findById(detail.getProductId()).orElse(null);
            assertCinchoSizePresent(product, detail.getSizeLabel());
        }
    }

    private void assertCinchoSizePresent(ProductEntity product, String size) throws BusinessException {
        if (!CinchoProductUtils.isCinchoLineForProduction(product) || !normalizeSize(size).isEmpty()) {
            return;
        }
        String label = product.getCode() != null ? product.getCode() : ("producto " + product.getId());
        throw new BusinessException(
                "El cincho " + label + " debe llevar talla en el envío. Indique la cantidad de cada talla antes de guardar o enviar.");
    }

    private String persistShipmentHardware(Long locationId, Long productId, String raw, String size)
            throws BusinessException, ResourceNotFoundException {
        if (productId == null) {
            return ProductHardwareCondition.normalizeStockDimension(raw);
        }
        LocationEntity location = locationId == null ? null : locationRepository.findById(locationId).orElse(null);
        ProductEntity product = productRepository.findById(productId)
                .orElseThrow(() -> new ResourceNotFoundException("Product", productId));
        if (KioskPosMode.isEntrecueros(location)) {
            return KioscoStockDimension.resolve(location, product, raw, false, size);
        }
        String hardware = ProductHardwareCondition.normalize(raw);
        return hardware != null ? hardware : "";
    }

    private String inferShipmentHardware(
            LocationEntity dest,
            ProductEntity product,
            ProductionOrderItemEntity item,
            String size
    ) {
        if (dest == null || product == null || !KioskPosMode.isEntrecueros(dest)) {
            return "";
        }
        KioscoStockDimension.Kind kind = KioscoStockDimension.kind(dest, product);
        if (kind == KioscoStockDimension.Kind.NONE) {
            return ProductHardwareCondition.NUEVO;
        }
        if (kind == KioscoStockDimension.Kind.PARA) {
            String audience = ProductCinchoAudience.normalize(item.getBrandName());
            if (audience != null) {
                return audience;
            }
            return ProductCinchoAudience.fromSize(size);
        }
        if (kind == KioscoStockDimension.Kind.WALLET) {
            return ProductHardwareCondition.resolveWalletDimension(item.getBrandName());
        }
        if (kind == KioscoStockDimension.Kind.MARCA) {
            return ProductBrandNames.normalize(item.getBrandName());
        }
        return "";
    }

    private int extractTrailingSequence(String shipmentNumber) {
        if (shipmentNumber == null) return 0;
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("(\\d+)$").matcher(shipmentNumber.trim());
        if (!matcher.find()) return 0;
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private List<ProductShipmentRequest.ProductShipmentDetailRequest> normalizeShipmentProducts(
            List<ProductShipmentRequest.ProductShipmentDetailRequest> products)
            throws ResourceNotFoundException, BusinessException {
        Map<String, BigDecimal> groupedQuantities = new java.util.LinkedHashMap<>();
        Map<String, Long> keyToProductId = new HashMap<>();
        Map<String, Long> keyToColorId = new HashMap<>();
        Map<String, String> keyToSize = new HashMap<>();
        Map<String, String> keyToHardware = new HashMap<>();
        Map<String, BigDecimal> keyToUnitPrice = new HashMap<>();
        Map<String, BigDecimal> keyToSuggested = new HashMap<>();

        if (products != null) {
            for (ProductShipmentRequest.ProductShipmentDetailRequest productRequest : products) {
                if (productRequest == null || productRequest.getProductId() == null) continue;
                if (productRequest.getQuantity() == null ||
                        productRequest.getQuantity().compareTo(BigDecimal.ZERO) <= 0) {
                    continue;
                }
                if (!productRepository.existsById(productRequest.getProductId())) {
                    throw new ResourceNotFoundException("Product", productRequest.getProductId());
                }
                String normalizedSize = normalizeSize(productRequest.getSize());
                String hardware = productRequest.getHardwareCondition() == null
                        || productRequest.getHardwareCondition().isBlank()
                        ? ""
                        : ProductHardwareCondition.normalizeStockDimension(productRequest.getHardwareCondition());
                String key = productRequest.getProductId() + ":" +
                        (productRequest.getColorId() == null ? "null" : productRequest.getColorId()) + ":" +
                        normalizedSize + ":" + hardware;
                groupedQuantities.merge(key, productRequest.getQuantity(), BigDecimal::add);
                keyToProductId.put(key, productRequest.getProductId());
                keyToColorId.put(key, productRequest.getColorId());
                keyToSize.put(key, normalizedSize);
                keyToHardware.put(key, hardware);
                if (productRequest.getUnitPrice() != null && !keyToUnitPrice.containsKey(key)) {
                    keyToUnitPrice.put(key, productRequest.getUnitPrice());
                }
                if (productRequest.getSuggestedQuantity() != null) {
                    keyToSuggested.merge(key, productRequest.getSuggestedQuantity(), BigDecimal::add);
                }
            }
        }

        return groupedQuantities.entrySet().stream()
                .map(entry -> ProductShipmentRequest.ProductShipmentDetailRequest.builder()
                        .productId(keyToProductId.get(entry.getKey()))
                        .colorId(keyToColorId.get(entry.getKey()))
                        .size(keyToSize.getOrDefault(entry.getKey(), ""))
                        .hardwareCondition(keyToHardware.getOrDefault(entry.getKey(), ""))
                        .quantity(entry.getValue())
                        .unitPrice(keyToUnitPrice.get(entry.getKey()))
                        .suggestedQuantity(keyToSuggested.get(entry.getKey()))
                        .build())
                .collect(Collectors.toList());
    }

    private BigDecimal normalizeShippingCost(BigDecimal raw) throws BusinessException {
        if (raw == null) {
            return null;
        }
        if (raw.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException("El costo de envío no puede ser negativo.");
        }
        return raw.setScale(2, java.math.RoundingMode.HALF_UP);
    }

    private String serializePackingItems(List<ProductShipmentRequest.PackingItemRequest> packingItems) {
        try {
            if (packingItems == null || packingItems.isEmpty()) {
                return null;
            }
            List<ProductShipmentRequest.PackingItemRequest> filtered = packingItems.stream()
                    .filter(item -> item != null
                            && item.getMaterialId() != null
                            && item.getMaterialId() > 0
                            && item.getQuantity() != null
                            && item.getQuantity().compareTo(BigDecimal.ZERO) > 0)
                    .collect(Collectors.toList());
            if (filtered.isEmpty()) {
                return null;
            }
            return objectMapper.writeValueAsString(filtered);
        } catch (Exception _err) {
            return null;
        }
    }

    private void assertNoDuplicateLfShipment(Long productionOrderId, Long locationId) throws BusinessException {
        List<ProductShipmentEntity> existing = shipmentRepository.findByProductionOrderId(productionOrderId);
        Optional<ProductShipmentEntity> confirmed = existing.stream()
                .filter(s -> java.util.Objects.equals(locationId, s.getLocationId()))
                .filter(s -> isActivePreparedShipment(s.getStatus()))
                .findFirst();
        if (confirmed.isPresent()) {
            throw new BusinessException(
                    "Esta orden ya tiene un envío generado ("
                            + confirmed.get().getShipmentNumber()
                            + "). Use Preparar envíos para reimprimir o consultar el envío existente.");
        }
    }

    /**
     * ENVP-nnnnn del envío; la OP guarda el de su envío vigente.
     * <ul>
     *   <li>Si la OP ya trae un ENVP apartado que ningún envío usa (órdenes anteriores al correlativo por envío, o un
     *       borrador que se volvió a generar), el envío lo toma en vez de gastar otro número: así el documento
     *       impreso, la orden y el cargo de cartera llevan el mismo.</li>
     *   <li>Si ese número ya lo tiene un envío vigente de la OP (un parcial anterior), este toma el siguiente y la OP
     *       conserva el del primero.</li>
     *   <li>Si el número de la OP quedó en un envío anulado, en un documento anulado o en otra orden, la OP pasa a
     *       mostrar el del envío nuevo.</li>
     * </ul>
     */
    private String allocateLfEnvpShipmentNumber(ProductionOrderEntity order) throws BusinessException {
        String reserved = safeTrim(order.getVendorShipmentNumber()).toUpperCase(Locale.ROOT);
        boolean documentVoided = order.getVendorShipmentVoidedAt() != null;
        if (!documentVoided && reserved.matches("ENVP-[0-9]+") && !shipmentRepository.existsByShipmentNumber(reserved)) {
            return reserved;
        }
        String number = opvVendorShipmentNumberService.nextNumber();
        boolean reservedIsLive = !documentVoided && !reserved.isEmpty()
                && shipmentRepository.findByProductionOrderId(order.getId()).stream()
                        .filter(s -> isActivePreparedShipment(s.getStatus()))
                        .anyMatch(s -> reserved.equalsIgnoreCase(safeTrim(s.getShipmentNumber())));
        if (!reservedIsLive) {
            order.setVendorShipmentNumber(number);
            order.setUpdatedBy(securityUtil.getCurrentUserId());
            productionOrderRepository.save(order);
        }
        return number;
    }

    /** Cinchos LF: si la OP no tiene ENVP, lo toma del correlativo (nunca fallback OPC-ENV). */
    private ProductionOrderEntity ensureLfEnvpOnOrderIfMissing(ProductionOrderEntity order) throws BusinessException {
        if (order.getVendorShipmentNumber() != null && !order.getVendorShipmentNumber().isBlank()) {
            return order;
        }
        return ensureLfEnvpOnOrderIfMissing(order, opvVendorShipmentNumberService.nextNumber());
    }

    private ProductionOrderEntity ensureLfEnvpOnOrderIfMissing(ProductionOrderEntity order, String envp)
            throws BusinessException {
        if (order.getVendorShipmentNumber() != null && !order.getVendorShipmentNumber().isBlank()) {
            return order;
        }
        order.setVendorShipmentNumber(envp);
        order.setUpdatedBy(securityUtil.getCurrentUserId());
        return productionOrderRepository.save(order);
    }

    /**
     * El documento anulado conserva su número. El siguiente envío de esa OP usa correlativo nuevo.
     * Luis Felipe no rota: vendor_shipment_number es el ENVP de la primera entrega y no se pisa.
     */
    private void rotateVendorNumberAfterCancellingShipment(ProductShipmentEntity cancelled) {
        if (cancelled == null || cancelled.getProductionOrderId() == null) {
            return;
        }
        ProductionOrderEntity order = productionOrderRepository.findById(cancelled.getProductionOrderId())
                .orElse(null);
        if (order == null || isLuisFelipeVendorOrder(order) || !vendorNumberAppliesToShipment(order, cancelled)) {
            return;
        }
        boolean otherActive = shipmentRepository.findByProductionOrderId(order.getId()).stream()
                .filter(s -> !Objects.equals(s.getId(), cancelled.getId()))
                .anyMatch(s -> isActivePreparedShipment(s.getStatus()));
        if (otherActive) {
            return;
        }
        assignNextVendorShipmentNumber(order);
    }

    private void rotateVendorShipmentNumberIfTaken(ProductionOrderEntity order) {
        if (order == null || isLuisFelipeVendorOrder(order)) {
            return;
        }
        String vendor = safeTrim(order.getVendorShipmentNumber());
        if (vendor.isEmpty()) {
            return;
        }
        if (shipmentRepository.existsByShipmentNumber(vendor)) {
            assignNextVendorShipmentNumber(order);
        }
    }

    private void assignNextVendorShipmentNumber(ProductionOrderEntity order) {
        if (order == null || isLuisFelipeVendorOrder(order)) {
            return;
        }
        String next = opiVendorShipmentNumberService.nextNumber();
        order.setVendorShipmentNumber(next);
        order.setUpdatedBy(securityUtil.getCurrentUserId());
        productionOrderRepository.save(order);
    }

    private boolean vendorNumberAppliesToShipment(ProductionOrderEntity order, ProductShipmentEntity shipment) {
        String vendor = safeTrim(order.getVendorShipmentNumber());
        String number = safeTrim(shipment.getShipmentNumber());
        if (vendor.isEmpty() || number.isEmpty()) {
            return false;
        }
        String vendorUp = vendor.toUpperCase(Locale.ROOT);
        String numberUp = number.toUpperCase(Locale.ROOT);
        return numberUp.equals(vendorUp) || numberUp.startsWith(vendorUp + "-");
    }

    private boolean isActivePreparedShipment(String status) {
        String st = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        return !st.isEmpty() && !"DRAFT".equals(st) && !"CANCELLED".equals(st);
    }

    private boolean isLuisFelipeVendorOrder(ProductionOrderEntity order) {
        if (order == null) {
            return false;
        }
        String seller = String.valueOf(order.getSellerName() == null ? "" : order.getSellerName()).trim().toUpperCase();
        return seller.contains("LUIS FELIPE");
    }

    private static String normalizeEntreCuerosToken(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        String nfd = java.text.Normalizer.normalize(value.trim(), java.text.Normalizer.Form.NFD);
        String withoutMarks = nfd.replaceAll("\\p{M}+", "");
        return withoutMarks.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
    }

    /**
     * OPK: orden NORMAL de kioscos (código OPK-…), fuera de Luis Felipe y Entre Cueros. Solo estas ponen sus envíos
     * a kiosco dentro de una distribución; OPCK y las demás siguen con envío directo.
     */
    boolean isKioskReplenishmentOrder(ProductionOrderEntity order) {
        if (order == null) {
            return false;
        }
        String orderType = order.getOrderType() == null ? "" : order.getOrderType().trim().toUpperCase(Locale.ROOT);
        String code = order.getCode() == null ? "" : order.getCode().trim().toUpperCase(Locale.ROOT);
        return "NORMAL".equals(orderType)
                && code.startsWith("OPK")
                && !isLuisFelipeVendorOrder(order)
                && !isEntreCuerosCustomerOpv(order);
    }

    /** Liga la OPK a una distribución: la que ya tenga (p. ej. la reposición que la sugirió) o una MANUAL nueva. */
    private ProductionOrderEntity ensureOpkDistribution(ProductionOrderEntity order) {
        if (order.getDistributionId() != null && distributionRepository.existsById(order.getDistributionId())) {
            return order;
        }
        Long userId = securityUtil.getCurrentUserId();
        ProductDistributionEntity created = distributionRepository.save(ProductDistributionEntity.builder()
                .distributionNumber(generateDistributionNumber())
                .distributionDate(LocalDate.now())
                .status("IN_PROGRESS")
                .origin(DistributionOrigin.MANUAL)
                .description("Envíos de " + (order.getCode() == null ? "OPK #" + order.getId() : order.getCode()))
                .createdBy(userId)
                .updatedBy(userId)
                .build());
        order.setDistributionId(created.getId());
        order.setUpdatedBy(userId);
        return productionOrderRepository.save(order);
    }

    /** Distribución existente y abierta donde meter un envío a kiosco sin OP. */
    private Long requireOpenDistribution(Long requestedDistributionId)
            throws ResourceNotFoundException, BusinessException {
        ProductDistributionEntity dist = distributionRepository.findById(requestedDistributionId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductDistribution", requestedDistributionId));
        if ("COMPLETED".equalsIgnoreCase(safeTrim(dist.getStatus()))) {
            throw new BusinessException("La distribución " + dist.getDistributionNumber() + " ya está completada.");
        }
        return dist.getId();
    }

    static boolean isPendingProductionShipment(ProductShipmentEntity shipment) {
        return shipment != null
                && "DRAFT".equalsIgnoreCase(shipment.getStatus() == null ? "" : shipment.getStatus().trim())
                && shipment.getNotes() != null
                && shipment.getNotes().contains(PENDING_PRODUCTION_TAG);
    }

    private Optional<ProductShipmentEntity> findPendingProductionShipment(Long distributionId, Long locationId) {
        return shipmentRepository.findByDistributionIdAndLocationIdOrderByIdAsc(distributionId, locationId).stream()
                .filter(s -> s.getProductionOrderId() == null)
                .filter(ProductDistributionService::isPendingProductionShipment)
                .findFirst();
    }

    static String stripPendingProductionTag(String notes) {
        if (notes == null || !notes.contains(PENDING_PRODUCTION_TAG)) {
            return notes;
        }
        String cleaned = java.util.Arrays.stream(notes.split("\\R"))
                .filter(line -> !line.trim().equals(PENDING_PRODUCTION_TAG))
                .collect(Collectors.joining("\n"))
                .trim();
        return cleaned.isEmpty() ? null : cleaned;
    }

    private static String suggestedKey(Long productId, Long colorId, String size) {
        return productId + "|" + (colorId == null ? "" : colorId) + "|"
                + (size == null ? "" : size.trim().toUpperCase(Locale.ROOT));
    }

    private boolean isEntreCuerosCustomerOpv(ProductionOrderEntity order) {
        if (order == null) {
            return false;
        }
        String orderType = order.getOrderType() == null ? "" : order.getOrderType().trim().toUpperCase(Locale.ROOT);
        String code = order.getCode() == null ? "" : order.getCode().trim().toUpperCase(Locale.ROOT);
        if ("INTERNA".equals(orderType) || "CLIENTE_KIOSKO".equals(orderType) || isCinchoOrderType(orderType)) {
            return false;
        }
        boolean opvOrder = "MARCAS".equals(orderType) || "OPV".equals(orderType) || code.startsWith("OPV-");
        if (!opvOrder) {
            return false;
        }
        return normalizeEntreCuerosToken(order.getCustomerName()).contains("ENTRECUEROS");
    }

    private String resolveLfDefaultDestination(ProductionOrderEntity order) {
        if (order.getCustomerId() != null) {
            Optional<CustomerEntity> customer = customerRepository.findById(order.getCustomerId());
            if (customer.isPresent()) {
                String address = customer.get().getAddress();
                if (address != null && !address.isBlank()) {
                    return address.trim();
                }
            }
        }
        if (order.getCustomerName() != null && !order.getCustomerName().isBlank()) {
            return order.getCustomerName().trim();
        }
        return "";
    }

    private List<ProductShipmentRequest.PackingItemRequest> parsePackingItemsFromOrderObservations(
            ProductionOrderEntity order) {
        if (order == null || order.getObservations() == null) {
            return List.of();
        }
        String packingRaw = "";
        for (String line : order.getObservations().lines().toList()) {
            if (line.startsWith(OPV_PACKING_TAG)) {
                packingRaw = line.substring(OPV_PACKING_TAG.length()).trim();
                break;
            }
        }
        if (packingRaw.isEmpty()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> parsed = objectMapper.readValue(
                    packingRaw, new TypeReference<List<Map<String, Object>>>() {});
            List<ProductShipmentRequest.PackingItemRequest> items = new ArrayList<>();
            for (Map<String, Object> item : parsed) {
                if (item == null || item.get("materialId") == null) {
                    continue;
                }
                Long materialId = Long.valueOf(String.valueOf(item.get("materialId")));
                BigDecimal quantity = item.get("quantity") == null
                        ? BigDecimal.ZERO
                        : new BigDecimal(String.valueOf(item.get("quantity")));
                BigDecimal unitPrice = item.get("unitPrice") == null
                        ? BigDecimal.ZERO
                        : new BigDecimal(String.valueOf(item.get("unitPrice")));
                if (quantity.compareTo(BigDecimal.ZERO) > 0) {
                    items.add(ProductShipmentRequest.PackingItemRequest.builder()
                            .materialId(materialId)
                            .quantity(quantity)
                            .unitPrice(unitPrice)
                            .build());
                }
            }
            return items;
        } catch (Exception _err) {
            return List.of();
        }
    }

    private List<ProductShipmentResponse.PackingItemResponse> parsePackingItems(String packingItemsRaw) {
        return readPackingItems(packingItemsRaw).stream()
                .map(item -> toPackingItemResponse(
                        item,
                        materialRepository.findById(item.getMaterialId()).orElse(null)))
                .collect(Collectors.toList());
    }

    /** Parsea packing_items y deja solo líneas válidas (material y cantidad &gt; 0); no consulta materiales. */
    private List<ProductShipmentRequest.PackingItemRequest> readPackingItems(String packingItemsRaw) {
        try {
            if (packingItemsRaw == null || packingItemsRaw.trim().isEmpty()) {
                return List.of();
            }
            List<ProductShipmentRequest.PackingItemRequest> parsed = objectMapper.readValue(
                    packingItemsRaw,
                    new TypeReference<List<ProductShipmentRequest.PackingItemRequest>>() {}
            );
            return parsed.stream()
                    .filter(item -> item != null
                            && item.getMaterialId() != null
                            && item.getMaterialId() > 0
                            && item.getQuantity() != null
                            && item.getQuantity().compareTo(BigDecimal.ZERO) > 0)
                    .collect(Collectors.toList());
        } catch (Exception _err) {
            return List.of();
        }
    }

    private ProductShipmentResponse.PackingItemResponse toPackingItemResponse(
            ProductShipmentRequest.PackingItemRequest item,
            MaterialEntity material) {
        return ProductShipmentResponse.PackingItemResponse.builder()
                .materialId(item.getMaterialId())
                .materialSku(material != null ? material.getSku() : null)
                .materialName(material != null ? material.getName() : null)
                .quantity(item.getQuantity())
                .unitPrice(item.getUnitPrice())
                .build();
    }
}
