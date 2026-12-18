package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.request.PartialReleaseUpsertRequest;
import com.fossiles.fossilescorebackend.application.dto.request.ProductShipmentRequest;
import com.fossiles.fossilescorebackend.application.dto.request.ProductionOrderItemPricesRequest;
import com.fossiles.fossilescorebackend.application.dto.request.ProductionOrderItemRequest;
import com.fossiles.fossilescorebackend.application.dto.request.ProductionOrderRequest;
import com.fossiles.fossilescorebackend.application.dto.request.WarehouseUnitReceiptRequest;
import com.fossiles.fossilescorebackend.infrastructure.util.CinchoProductUtils;
import com.fossiles.fossilescorebackend.infrastructure.util.CinchoSizeKeys;
import com.fossiles.fossilescorebackend.infrastructure.util.ProductionOrderItemPricing;
import com.fossiles.fossilescorebackend.infrastructure.util.ProductionOrderPlanPriority;
import com.fossiles.fossilescorebackend.infrastructure.util.ProductInventorySizesJson;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import com.fossiles.fossilescorebackend.application.dto.response.*;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.service.ProductInventoryService;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.*;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.*;
import com.fossiles.fossilescorebackend.application.service.CustomerShipmentDispatchService;
import com.fossiles.fossilescorebackend.application.service.InternalShipmentRequestService;
import com.fossiles.fossilescorebackend.application.service.OnlineSaleService;
import com.fossiles.fossilescorebackend.application.service.ProductDistributionService;
import com.fossiles.fossilescorebackend.application.service.ProductionOrderPartialReleaseService;
import com.fossiles.fossilescorebackend.application.service.ProductionOrderCodeService;
import com.fossiles.fossilescorebackend.application.service.ProductionOrderItemSyncService;
import com.fossiles.fossilescorebackend.application.service.SmartMaterialRequestService;
import com.fossiles.fossilescorebackend.application.service.ProductionAutoPlannerService;
import com.fossiles.fossilescorebackend.application.service.ProductionOrderWarehouseUnitService;
import com.fossiles.fossilescorebackend.application.service.WarehouseOrderViewAssembler;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.net.URI;
import java.util.*;
import java.util.stream.Collectors;
import com.fossiles.fossilescorebackend.application.dto.response.PageResponse;
import com.fossiles.fossilescorebackend.application.dto.response.ProductionOrderListItemResponse;
import com.fossiles.fossilescorebackend.application.service.ProductionOrderListService;
import com.fossiles.fossilescorebackend.application.service.ProductionOrderLeatherEstimateService;
import com.fossiles.fossilescorebackend.application.service.ProductionOrderMaterialsEstimateService;
import com.fossiles.fossilescorebackend.application.service.ProductionOrderTimeEstimateService;
import org.springframework.format.annotation.DateTimeFormat;
import java.time.LocalDate;

@RestController
@RequestMapping("/api/production-orders")
@RequiredArgsConstructor
@Slf4j
public class ProductionOrderController {
    private static final String OPV_PACKING_TAG = "__OPV_PACKING__:";
    private static final String OPV_SHIPPING_TAG = "__OPV_SHIPPING__:";
    private static final Set<String> ALLOWED_BRANDS = Set.of(
            "LEVIS",
            "NAUTICA",
            "TOMMY HILFIGER",
            "LACOSTE",
            "ABERCROMBIE",
            "TIMBERLAND"
    );

    private final ProductionOrderRepository productionOrderRepository;
    private final ProductionOrderListService productionOrderListService;
    private final ProductionOrderItemRepository productionOrderItemRepository;
    private final ProductionOrderItemSyncService productionOrderItemSyncService;
    private final ProductRepository productRepository;
    private final ColorRepository colorRepository;
    private final CustomerRepository customerRepository;
    private final DocumentSeriesRepository documentSeriesRepository;
    private final SmartMaterialRequestService smartMaterialRequestService;
    private final ProductionAutoPlannerService productionAutoPlannerService;
    private final com.fossiles.fossilescorebackend.application.service.ProductionCenterCache productionCenterCache;
    private final com.fossiles.fossilescorebackend.application.service.OnlineSalesReadCache onlineSalesReadCache;
    private final ProductionOrderCodeService productionOrderCodeService;
    private final WarehouseOrderViewAssembler warehouseOrderViewAssembler;
    private final CustomerShipmentDispatchService customerShipmentDispatchService;
    private final OnlineSaleService onlineSaleService;
    private final ProductDistributionRepository distributionRepository;
    private final ProductShipmentRepository shipmentRepository;
    private final ProductShipmentDetailRepository shipmentDetailRepository;
    private final LocationRepository locationRepository;
    private final OnlineSaleRepository onlineSaleRepository;
    private final OnlineSaleItemRepository onlineSaleItemRepository;
    private final TaskRepository taskRepository;
    private final TaskItemRepository taskItemRepository;
    private final com.fossiles.fossilescorebackend.application.service.ProductionOrderTaskLinkService productionOrderTaskLinkService;
    private final MaterialConsumptionRepository materialConsumptionRepository;
    private final MaterialRepository materialRepository;
    private final InventoryLocationTypeRepository inventoryLocationTypeRepository;
    private final ProductInventoryService productInventoryService;
    private final com.fossiles.fossilescorebackend.application.service.MaterialConsumptionService materialConsumptionService;
    private final ProductDistributionService productDistributionService;
    private final com.fossiles.fossilescorebackend.application.service.CustomerAccountService customerAccountService;
    private final ProductionOrderPartialReleaseService productionOrderPartialReleaseService;
    private final ProductionOrderWarehouseUnitService productionOrderWarehouseUnitService;
    private final InternalShipmentRequestService internalShipmentRequestService;
    private final ProductionOrderTimeEstimateService productionOrderTimeEstimateService;
    private final ProductionOrderLeatherEstimateService productionOrderLeatherEstimateService;
    private final com.fossiles.fossilescorebackend.application.service.ProductionLeatherDemandService productionLeatherDemandService;
    private final ProductionOrderMaterialsEstimateService productionOrderMaterialsEstimateService;
    private final com.fossiles.fossilescorebackend.application.service.ProductionDeskCountService productionDeskCountService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * Listado completo sin paginar. Lo consumen diez pantallas que esperan un arreglo, por
     * eso su forma no se toca; quien quiera paginado usa {@link #getPage}.
     *
     * <p><b>Ya no escribe.</b> Antes asignaba correlativos ENVP mientras respondia, asi que
     * abrir cualquiera de esas diez pantallas insertaba numeros en la base: una peticion de
     * lectura escribiendo, sin tomar ningun bloqueo —dos personas abriendo el listado a la
     * vez podian colisionar— y con un calculo que cargaba en memoria los correlativos de dos
     * tablas por cada fila sin numero.
     *
     * <p>La asignacion vive donde corresponde, al crear y al actualizar la orden. Para las
     * que quedaron sin numero de antes esta {@code scripts/backfill-opv-vendor-shipment-number.sql},
     * que hay que correr ANTES de desplegar este cambio. {@link #getById} la conserva como
     * ultima red mientras ese relleno no haya corrido en produccion.
     */
    /**
     * @param cached {@code true} lo sirve desde la caché del Centro de Producción (hasta 2 min,
     *               invalidada al escribir órdenes o planificar). Por defecto no: Bodega, Envíos
     *               y las demás pantallas que usan este listado necesitan el dato al instante.
     */
    @GetMapping
    @Transactional(readOnly = true)
    public ResponseEntity<List<ProductionOrderResponse>> getAll(
            @RequestParam(name = "cached", defaultValue = "false") boolean cached) {
        if (cached) {
            return ResponseEntity.ok(productionCenterCache.orders(this::listAllOrders));
        }
        return ResponseEntity.ok(listAllOrders());
    }

    private List<ProductionOrderResponse> listAllOrders() {
        return toResponses(productionOrderRepository.findAll());
    }

    /**
     * Listado paginado de órdenes: filtra, ordena y recorta en la base de datos.
     *
     * <p>Endpoint aparte a propósito. {@code GET /api/production-orders} lo consumen once
     * pantallas y diez tratan la respuesta como un arreglo sin ninguna guarda: cambiarle la
     * forma para paginarlo rompería Bodega, Preparar Envíos, Trazabilidad, Reportes, Cuero,
     * el Dashboard y el Centro de Producción por una mejora pedida en una sola pantalla.
     *
     * <p>A diferencia del antiguo, este no escribe: no asigna correlativos de envío al leer.
     *
     * @param family  OPL | OPK | OPV | OPI | OPCK | OPD | OPC, o ALL
     * @param status  estado exacto de la orden, o ALL
     * @param process ALL | ACTIVE | PRODUCTION | BODEGA | READY | CANCELLED
     * @param from    primer día incluido, por fecha de creación (yyyy-MM-dd)
     * @param to      último día incluido, completo (yyyy-MM-dd)
     */
    @GetMapping("/page")
    public ResponseEntity<PageResponse<ProductionOrderListItemResponse>> getPage(
            @RequestParam(required = false) String family,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String process,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "30") int size
    ) throws BusinessException {
        return ResponseEntity.ok(productionOrderListService.list(
                family, status, process, search, from, to, page, size));
    }

    /**
     * Búsqueda rápida para filtros de Preparar envíos.
     * Devuelve solo campos de listado (sin ítems). Sin query: recientes; con query: todos los matches (tope alto).
     */
    @GetMapping("/prepare-search")
    @Transactional(readOnly = true)
    public ResponseEntity<List<PrepareOrderSearchItemResponse>> searchForPrepare(
            @RequestParam String kind,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Integer limit
    ) throws BusinessException {
        String normalizedKind = kind == null ? "" : kind.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("OPV", "OPI", "OPC", "OPCK", "OPK").contains(normalizedKind)) {
            throw new BusinessException("kind inválido. Use OPV, OPI, OPC, OPCK u OPK.");
        }
        String normalizedQ = q == null ? "" : q.trim();
        // Sin texto: preview reciente (rápido). Con texto: sin tope práctico bajo.
        int defaultLimit = normalizedQ.isEmpty() ? 80 : 5000;
        int maxLimit = normalizedQ.isEmpty() ? 120 : 10000;
        int safeLimit = limit == null ? defaultLimit : Math.min(Math.max(limit, 1), maxLimit);
        List<PrepareOrderSearchItemResponse> rows = productionOrderRepository
                .searchForPrepare(normalizedKind, normalizedQ, safeLimit)
                .stream()
                .map(row -> PrepareOrderSearchItemResponse.builder()
                        .id(row[0] == null ? null : ((Number) row[0]).longValue())
                        .code(row[1] == null ? null : String.valueOf(row[1]))
                        .customerName(row[2] == null ? null : String.valueOf(row[2]))
                        .sellerName(row[3] == null ? null : String.valueOf(row[3]))
                        .status(row[4] == null ? null : String.valueOf(row[4]))
                        .orderType(row[5] == null ? null : String.valueOf(row[5]))
                        .vendorShipmentNumber(row[6] == null ? null : String.valueOf(row[6]))
                        .build())
                .collect(Collectors.toList());
        return ResponseEntity.ok(rows);
    }

    @GetMapping("/{id}")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<ProductionOrderResponse> getById(@PathVariable Long id) throws ResourceNotFoundException {
        ProductionOrderEntity entity = productionOrderRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", id));
        return ResponseEntity.ok(toResponse(entity));
    }

    /**
     * Estima tiempo de producción de una OP en días hábiles (prd_time × qty,
     * mesas actuales, eficiencia de mesas del dashboard desde el corte KPI).
     * efficiencyFrom es opcional; por defecto usa el corte post-saneamiento.
     */
    @GetMapping("/{id}/production-time-estimate")
    @Transactional(readOnly = true)
    public ResponseEntity<ProductionOrderTimeEstimateResponse> getProductionTimeEstimate(
            @PathVariable Long id,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate efficiencyFrom)
            throws ResourceNotFoundException, BusinessException {
        return ResponseEntity.ok(productionOrderTimeEstimateService.estimate(id, efficiencyFrom));
    }

    /**
     * Cuero restante por OP: ft² por línea según color (product_variant_leather),
     * descontando lo ya usado con la misma regla que el dashboard de producción.
     */
    @GetMapping("/{id}/leather-estimate")
    @Transactional(readOnly = true)
    public ResponseEntity<ProductionOrderLeatherEstimateResponse> getLeatherEstimate(@PathVariable Long id)
            throws ResourceNotFoundException {
        return ResponseEntity.ok(productionOrderLeatherEstimateService.estimate(id));
    }

    /**
     * Materiales requeridos por OP según receta (BOM × cantidad de piezas).
     * Incluye disponible y faltante a pedir.
     */
    @GetMapping("/{id}/materials-estimate")
    @Transactional(readOnly = true)
    public ResponseEntity<ProductionOrderMaterialsEstimateResponse> getMaterialsEstimate(@PathVariable Long id)
            throws ResourceNotFoundException {
        return ResponseEntity.ok(productionOrderMaterialsEstimateService.estimate(id));
    }

    /**
     * Envíos de producto: distribución vinculada (si aplica) + envíos directos OPI/OPCK/OPC.
     */
    @GetMapping("/{id}/shipments")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<List<ProductShipmentResponse>> getShipmentsForOrder(@PathVariable Long id)
            throws ResourceNotFoundException {
        productionOrderRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", id));
        return ResponseEntity.ok(productDistributionService.getShipmentsLinkedToProductionOrder(id));
    }

    /**
     * Crear o actualizar envío sin distribución (INTERNA / CLIENTE_KIOSKO / OPC cinchos).
     */
    @PostMapping("/{id}/shipments")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<ProductShipmentResponse> createOrUpdateShipmentForOrder(
            @PathVariable Long id,
            @Valid @RequestBody ProductShipmentRequest request) throws ResourceNotFoundException, BusinessException {
        ProductShipmentResponse shipment = productDistributionService.createOrUpdateShipmentForProductionOrder(id, request);
        return ResponseEntity.ok(shipment);
    }

    /**
     * Genera envío CONFIRMED desde ítems de la OP (solo CINCHOS / CINCHOS_FOSSILES / CINCHOS_MARCAS).
     */
    @PostMapping("/{id}/shipments/generate-from-order")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<ProductShipmentResponse> generateShipmentFromOrder(
            @PathVariable Long id,
            @Valid @RequestBody com.fossiles.fossilescorebackend.application.dto.request.OpcShipmentGenerateRequest request)
            throws ResourceNotFoundException, BusinessException {
        // Con un parcial ya enviado, generar «desde la orden» manda solo lo que falta (no la orden completa otra vez).
        if (productionOrderPartialReleaseService.hasActivePartialShipment(id)) {
            return ResponseEntity.ok(productionOrderPartialReleaseService.generateRemainderShipment(id, request));
        }
        return ResponseEntity.ok(productDistributionService.generateShipmentFromProductionOrder(id, request));
    }

    /**
     * Anula documento de envío OPV/OPI impreso sin registro product_shipment activo.
     */
    @PutMapping("/{id}/void-shipment-document")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<ProductionOrderResponse> voidVendorShipmentDocument(@PathVariable Long id)
            throws ResourceNotFoundException, BusinessException {
        ProductionOrderEntity order = productDistributionService.voidVendorShipmentDocument(id);
        return ResponseEntity.ok(toResponse(order));
    }

    /** Liberaciones parciales (Luis Felipe) dentro de la OP. */
    @GetMapping("/{id}/partial-releases")
    @Transactional(readOnly = true)
    public ResponseEntity<PartialReleaseListResponse> listPartialReleases(
            @PathVariable Long id) throws ResourceNotFoundException, BusinessException {
        return ResponseEntity.ok(productionOrderPartialReleaseService.listForOrder(id));
    }

    @GetMapping("/{id}/partial-releases/{releaseId}")
    @Transactional(readOnly = true)
    public ResponseEntity<PartialReleaseResponse> getPartialRelease(
            @PathVariable Long id,
            @PathVariable Long releaseId) throws ResourceNotFoundException, BusinessException {
        return ResponseEntity.ok(productionOrderPartialReleaseService.getRelease(id, releaseId));
    }

    @PostMapping("/{id}/partial-releases")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<PartialReleaseResponse> createPartialRelease(
            @PathVariable Long id,
            @RequestBody PartialReleaseUpsertRequest request)
            throws ResourceNotFoundException, BusinessException {
        return ResponseEntity.ok(productionOrderPartialReleaseService.createDraft(id, request));
    }

    @GetMapping("/type/{orderType}")
    public ResponseEntity<List<ProductionOrderResponse>> getByType(@PathVariable String orderType) {
        List<ProductionOrderResponse> orders = toResponses(productionOrderRepository.findByOrderType(orderType));
        return ResponseEntity.ok(orders);
    }

    @GetMapping("/status/{status}")
    public ResponseEntity<List<ProductionOrderResponse>> getByStatus(@PathVariable String status) {
        List<ProductionOrderResponse> orders = toResponses(productionOrderRepository.findByStatus(status));
        return ResponseEntity.ok(orders);
    }

    @PostMapping
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<ProductionOrderResponse> create(@Valid @RequestBody ProductionOrderRequest request)
            throws BusinessException, ResourceNotFoundException {
        String effectiveOrderType = normalizeOrderType(request.getOrderType());

        // Validar que el tipo de orden sea válido
        if (!isValidOrderType(effectiveOrderType)) {
            throw new BusinessException("Invalid order type. Must be one of: CINCHOS, CINCHOS_FOSSILES, CINCHOS_MARCAS, MARCAS(OPV), NORMAL, DISTRIBUTION, VENTA_EN_LINEA, CLIENTE_KIOSKO, INTERNA(OPI)");
        }

        // Generar código automáticamente si no se proporciona
        String orderCode = request.getCode();
        if (orderCode == null || orderCode.trim().isEmpty()) {
            orderCode = productionOrderCodeService.generateNextCode(
                    effectiveOrderType, request.getSellerName(), request.getKioskOrder());
        }

        if (productionOrderRepository.existsByCode(orderCode)) {
            throw new BusinessException("Production order code already exists: " + orderCode);
        }

        ProductionOrderEntity entity = toEntity(request);
        entity.setOrderType(effectiveOrderType);
        applyCustomerFields(entity, request, effectiveOrderType);
        applyDefaultSchedulingPriority(entity, effectiveOrderType);
        entity.setCode(orderCode);
        boolean isInternaOpi = "INTERNA".equals(effectiveOrderType);
        if (isInternaOpi) {
            entity.setStatus("DRAFT");
        }
        if (request.getItems() != null) {
            for (ProductionOrderItemRequest itemRequest : request.getItems()) {
                validateProductionOrderItemRequest(itemRequest, effectiveOrderType);
            }
        }
        ProductionOrderEntity saved = productionOrderRepository.save(entity);

        // Guardar items
        if (request.getItems() != null && !request.getItems().isEmpty()) {
            final Long savedProductionOrderId = saved.getId();
            List<ProductionOrderItemEntity> items = new ArrayList<>();
            for (ProductionOrderItemRequest itemRequest : request.getItems()) {
                items.add(ProductionOrderItemEntity.builder()
                        .productionOrderId(savedProductionOrderId)
                        .productId(itemRequest.getProductId())
                        .colorId(itemRequest.getColorId())
                        .brandName(normalizeItemBrandNameForStorage(effectiveOrderType, itemRequest.getBrandName()))
                        .quantity(itemRequest.getQuantity())
                        .warehouseReceivedQty(0)
                        .sizesData(sizesDataFor(itemRequest))
                        .observations(itemRequest.getObservations())
                        .unitPrice(itemRequest.getUnitPrice())
                        .unitPricesJson(convertUnitPricesToJson(itemRequest.getUnitPrices()))
                        .build());
            }
            productionOrderItemRepository.saveAll(items);
        }

        // Generar solicitudes de materiales automáticamente si falta stock (no en OPI borrador).
        // Una sola pasada: la primera línea con receta crea la solicitud; el resto no se vuelve a consultar.
        try {
            if (!isInternaOpi && request.getItems() != null && !request.getItems().isEmpty()) {
                smartMaterialRequestService.checkAndGenerateFirstRequestForProductionOrder(
                        saved.getId(), request.getItems());
            }
        } catch (Exception e) {
            // Log error pero no fallar la creación de la orden
            System.err.println("Error al generar solicitudes automáticas de materiales: " + e.getMessage());
            e.printStackTrace();
        }

        if (isInternaOpi) {
            List<ProductionOrderItemEntity> savedItems =
                    productionOrderItemRepository.findByProductionOrderId(saved.getId());
            internalShipmentRequestService.createRequestForManualOpi(saved, savedItems);
        } else {
            productionAutoPlannerService.planQuietly(saved.getId());
        }

        return ResponseEntity.created(URI.create("/api/production-orders/" + saved.getId()))
                .body(toResponse(saved));
    }

    @PutMapping("/{id}")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<ProductionOrderResponse> update(@PathVariable Long id, 
            @Valid @RequestBody ProductionOrderRequest request)
            throws ResourceNotFoundException, BusinessException {
        ProductionOrderEntity entity = productionOrderRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", id));

        String requestedOrderType = request.getOrderType() != null ? request.getOrderType() : entity.getOrderType();
        String effectiveOrderType = normalizeOrderType(requestedOrderType);

        if (!entity.getCode().equals(request.getCode()) 
                && productionOrderRepository.existsByCode(request.getCode())) {
            throw new BusinessException("Production order code already exists: " + request.getCode());
        }

        // Validar tipo de orden
        if (!isValidOrderType(effectiveOrderType)) {
            throw new BusinessException("Invalid order type. Must be one of: CINCHOS, CINCHOS_FOSSILES, CINCHOS_MARCAS, MARCAS(OPV), NORMAL, DISTRIBUTION, VENTA_EN_LINEA, CLIENTE_KIOSKO, INTERNA(OPI)");
        }

        if (request.getItems() != null) {
            for (ProductionOrderItemRequest itemRequest : request.getItems()) {
                validateProductionOrderItemRequest(itemRequest, effectiveOrderType);
            }
        }

        updateEntity(entity, request);
        entity.setOrderType(effectiveOrderType);
        applyDefaultSchedulingPriority(entity, effectiveOrderType);
        applyCustomerFields(entity, request, effectiveOrderType);
        ProductionOrderEntity updated = productionOrderRepository.save(entity);

        if (request.getItems() != null) {
            List<String> adjustments = productionOrderItemSyncService.sync(
                    updated.getId(), effectiveOrderType, request.getItems(), request.getQuantityChangeReason());
            if (adjustments != null && !adjustments.isEmpty()) {
                recordQuantityAdjustment(updated, request.getQuantityChangeReason().trim(), adjustments);
            }
        }

        return ResponseEntity.ok(toResponse(updated));
    }

    /**
     * Deja rastro de un ajuste de cantidad por debajo de lo asignado/recibido: log del servidor y,
     * si cabe en el campo (1000 caracteres, compartido con el empaque), una línea en las observaciones.
     */
    private void recordQuantityAdjustment(ProductionOrderEntity order, String reason, List<String> adjustments) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String user = auth != null && auth.getName() != null ? auth.getName() : "desconocido";
        String detail = String.join("; ", adjustments);
        log.warn("Ajuste de cantidad bajo lo asignado/recibido en {} por {}. Motivo: {}. Líneas: {}",
                order.getCode(), user, reason, detail);
        String note = "[Ajuste de cantidad " + LocalDate.now(java.time.ZoneId.of("America/Guatemala"))
                + " por " + user + "] " + reason + " — " + detail;
        String current = order.getObservations() == null ? "" : order.getObservations().trim();
        String next = current.isEmpty() ? note : current + "\n" + note;
        if (next.length() <= 1000) {
            order.setObservations(next);
            productionOrderRepository.save(order);
        }
    }

    /**
     * Actualiza precios unitarios (y por talla) sin borrar/recrear ítems.
     * También sincroniza {@code product_shipment_detail.unit_price} de envíos ya existentes.
     */
    @PutMapping("/{id}/item-prices")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<ProductionOrderResponse> updateItemPrices(
            @PathVariable Long id,
            @RequestBody ProductionOrderItemPricesRequest request) throws ResourceNotFoundException, BusinessException {
        ProductionOrderEntity entity = productionOrderRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", id));
        if (request == null || request.getItems() == null || request.getItems().isEmpty()) {
            throw new BusinessException("Debe enviar al menos un ítem con precio.");
        }

        if (request.getShippingCost() != null) {
            OrderMeta existingMeta = parseOrderMeta(entity.getObservations());
            List<ProductionOrderRequest.PackingItemRequest> packing = existingMeta.packingItems.stream()
                    .map(item -> ProductionOrderRequest.PackingItemRequest.builder()
                            .materialId(item.materialId)
                            .quantity(item.quantity)
                            .unitPrice(item.unitPrice)
                            .build())
                    .collect(Collectors.toList());
            entity.setObservations(composeOrderObservations(
                    existingMeta.baseObservations, packing, request.getShippingCost()));
            productionOrderRepository.save(entity);
        }

        List<ProductionOrderItemEntity> existingItems = productionOrderItemRepository.findByProductionOrderId(id);
        Map<String, ProductionOrderItemEntity> byKey = new LinkedHashMap<>();
        for (ProductionOrderItemEntity item : existingItems) {
            byKey.put(itemPriceMatchKey(item.getProductId(), item.getColorId()), item);
        }
        int itemsPriced = 0;

        for (ProductionOrderItemPricesRequest.ItemPrice priceRow : request.getItems()) {
            if (priceRow == null || priceRow.getProductId() == null) {
                continue;
            }
            ProductionOrderItemEntity item = byKey.get(itemPriceMatchKey(priceRow.getProductId(), priceRow.getColorId()));
            if (item == null) {
                item = existingItems.stream()
                        .filter(row -> priceRow.getProductId().equals(row.getProductId()))
                        .findFirst()
                        .orElse(null);
            }
            if (item == null) {
                continue;
            }
            if (priceRow.getUnitPrice() != null) {
                item.setUnitPrice(priceRow.getUnitPrice());
            }
            Map<String, BigDecimal> normalizedPrices = null;
            if (priceRow.getUnitPrices() != null && !priceRow.getUnitPrices().isEmpty()) {
                normalizedPrices = new LinkedHashMap<>();
                for (Map.Entry<String, BigDecimal> e : priceRow.getUnitPrices().entrySet()) {
                    String k = ProductInventorySizesJson.normalizeKey(e.getKey());
                    if (k.isEmpty() || e.getValue() == null) {
                        continue;
                    }
                    normalizedPrices.put(k, e.getValue());
                }
            }
            item.setUnitPricesJson(convertUnitPricesToJson(normalizedPrices));
            productionOrderItemRepository.save(item);
            itemsPriced++;
        }

        List<ProductionOrderItemEntity> refreshedItems = productionOrderItemRepository.findByProductionOrderId(id);
        syncShipmentDetailUnitPrices(id, refreshedItems);
        int linesPriced = applyRequestedPricesToUnmatchedShipmentLines(id, request.getItems(), refreshedItems);
        if (itemsPriced == 0 && linesPriced == 0 && request.getShippingCost() == null) {
            throw new BusinessException(
                    "No se guardó ningún precio: la orden no tiene ítems ni líneas de envío que coincidan con ese "
                            + "producto y color.");
        }
        // Un envío ya despachado cobra lo que lleva: su cargo sigue a los precios de sus líneas.
        for (ProductShipmentEntity shipment : shipmentRepository.findByProductionOrderId(id)) {
            customerAccountService.syncShipmentEntries(shipment.getId());
        }

        return ResponseEntity.ok(toResponse(entity));
    }

    /**
     * Actualiza solo empaques SUM- y costo de envío de la orden (meta en observaciones), sin tocar ítems.
     * Lo usa Preparar envíos en el documento OPV armado desde la orden (sin fila en product_shipment).
     * El PUT general sincroniza las líneas y rechaza quitar una que tenga tareas o unidades de bodega.
     */
    @PutMapping("/{id}/packing")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<ProductionOrderResponse> updatePacking(
            @PathVariable Long id,
            @RequestBody ProductionOrderRequest request) throws ResourceNotFoundException {
        ProductionOrderEntity entity = productionOrderRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", id));
        OrderMeta existingMeta = parseOrderMeta(entity.getObservations());
        List<ProductionOrderRequest.PackingItemRequest> packing = request != null && request.getPackingItems() != null
                ? request.getPackingItems()
                : existingMeta.packingItems.stream()
                        .map(item -> ProductionOrderRequest.PackingItemRequest.builder()
                                .materialId(item.materialId)
                                .quantity(item.quantity)
                                .unitPrice(item.unitPrice)
                                .build())
                        .collect(Collectors.toList());
        BigDecimal shippingCost = request != null && request.getShippingCost() != null
                ? request.getShippingCost()
                : existingMeta.shippingCost;
        entity.setObservations(composeOrderObservations(existingMeta.baseObservations, packing, shippingCost));
        productionOrderRepository.save(entity);
        return ResponseEntity.ok(toResponse(entity));
    }

    @DeleteMapping("/{id}")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<Void> delete(@PathVariable Long id) throws ResourceNotFoundException {
        ProductionOrderEntity entity = productionOrderRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", id));
        
        // Eliminar primero los items asociados
        productionOrderItemRepository.deleteByProductionOrderId(id);
        
        // Luego eliminar la orden de producción
        productionOrderRepository.deleteById(id);
        
        return ResponseEntity.noContent().build();
    }

    /**
     * Cambia el estado solo de órdenes de cinchos gestionadas en la vista dedicada (tipos CINCHOS_FOSSILES / CINCHOS_MARCAS; correlativo unificado OPC, legado OPCF/OPCM).
     */
    @PutMapping("/{id}/status")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<ProductionOrderResponse> updateManagedCinchoOrderStatus(
            @PathVariable Long id,
            @RequestBody Map<String, String> body) throws ResourceNotFoundException, BusinessException {
        ProductionOrderEntity entity = productionOrderRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", id));
        String orderType = String.valueOf(entity.getOrderType() == null ? "" : entity.getOrderType()).trim().toUpperCase();
        if (!isManagedCinchoOrderType(orderType)) {
            throw new BusinessException("Solo se puede cambiar el estado por este endpoint en órdenes CINCHOS_FOSSILES u CINCHOS_MARCAS.");
        }
        String rawStatus = body == null ? null : body.get("status");
        String nextStatus = String.valueOf(rawStatus == null ? "" : rawStatus).trim().toUpperCase();
        String prevStatus = String.valueOf(entity.getStatus() == null ? "" : entity.getStatus()).trim().toUpperCase();
        if (!isValidManagedCinchoOrderStatus(nextStatus)) {
            throw new BusinessException("Estado inválido. Use: PENDING, IN_PROGRESS, COMPLETED o CANCELLED.");
        }
        if ("IN_PROGRESS".equals(nextStatus) && "PENDING".equals(prevStatus)) {
            materialConsumptionService.assertManagedCinchoOrderMaterialsAvailable(id);
        }
        entity.setStatus(nextStatus);
        ProductionOrderEntity saved = productionOrderRepository.save(entity);
        return ResponseEntity.ok(toResponse(saved));
    }

    // ==================== CUSTOMER SHIPMENTS (Online Sales) ====================

    /**
     * Returns items grouped by customer (online sale) for a VENTA_EN_LINEA order.
     * Each group = one shipment to a customer.
     */
    @GetMapping("/{id}/customer-shipments")
    @Transactional(readOnly = true)
    public ResponseEntity<List<CustomerShipmentResponse>> getCustomerShipments(@PathVariable Long id)
            throws ResourceNotFoundException {
        ProductionOrderEntity po = productionOrderRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Production Order", id));

        List<Long> saleIds = productionOrderItemRepository.findDistinctOnlineSaleIdsByProductionOrderId(id);
        List<CustomerShipmentResponse> shipments = new ArrayList<>();
        if (saleIds.isEmpty()) {
            return ResponseEntity.ok(shipments);
        }
        // Líneas de la OP, productos y colores una sola vez (antes por venta y por línea).
        List<ProductionOrderItemEntity> orderItems = productionOrderItemRepository.findByProductionOrderId(id);
        Map<Long, ProductEntity> productsById = byIds(orderItems, ProductionOrderItemEntity::getProductId,
                productRepository::findAllById, ProductEntity::getId);
        Map<Long, ColorEntity> colorsById = byIds(orderItems, ProductionOrderItemEntity::getColorId,
                colorRepository::findAllById, ColorEntity::getId);

        for (Long saleId : saleIds) {
            OnlineSaleEntity sale = onlineSaleRepository.findById(saleId).orElse(null);
            if (sale == null) continue;

            List<ProductionOrderItemEntity> items = orderItems.stream()
                    .filter(i -> saleId.equals(i.getOnlineSaleId()))
                    .toList();

            // Also fetch sale items for size info
            List<OnlineSaleItemEntity> saleItems = onlineSaleItemRepository
                    .findByOnlineSaleIdOrderByIdAsc(saleId);

            List<CustomerShipmentResponse.ShipmentItem> shipmentItems = items.stream()
                    .map(item -> {
                        ProductEntity product = item.getProductId() != null
                                ? productsById.get(item.getProductId()) : null;
                        ColorEntity color = item.getColorId() != null
                                ? colorsById.get(item.getColorId()) : null;

                        // Find matching sale item for size info (talla null = sin talla; antes reventaba con NPE)
                        String size = saleItems.stream()
                                .filter(si -> Objects.equals(si.getProductId(), item.getProductId())
                                        && Objects.equals(si.getColorId(), item.getColorId()))
                                .findFirst()
                                .map(OnlineSaleItemEntity::getSize)
                                .orElse(null);

                        return CustomerShipmentResponse.ShipmentItem.builder()
                                .productionOrderItemId(item.getId())
                                .productId(item.getProductId())
                                .productCode(product != null ? product.getCode() : null)
                                .productName(product != null ? product.getName() : null)
                                .colorId(item.getColorId())
                                .colorName(color != null ? color.getName() : null)
                                .quantity(item.getQuantity())
                                .size(size)
                                .build();
                    })
                    .collect(Collectors.toList());

            shipments.add(CustomerShipmentResponse.builder()
                    .onlineSaleId(sale.getId())
                    .saleNumber(sale.getSaleNumber())
                    .customerName(sale.getCustomerName())
                    .address(sale.getAddress())
                    .phone(sale.getPhone())
                    .phone2(sale.getPhone2())
                    .shipmentNumber(sale.getShipmentNumber())
                    .shippingCarrier(sale.getShippingCarrier())
                    .guideNumber(sale.getGuideNumber())
                    .paymentMethod(sale.getPaymentMethod())
                    .saleStatus(sale.getStatus())
                    .saleDate(sale.getSaleDate())
                    .totalAmount(sale.getTotalAmount())
                    .shippingCost(sale.getShippingCost())
                    .packaging(sale.getPackaging())
                    .items(shipmentItems)
                    .build());
        }

        return ResponseEntity.ok(shipments);
    }

    /**
     * Mark a customer shipment as dispatched (updates online sale status to ENVIADO).
     */
    @PutMapping("/{id}/dispatch-customer/{onlineSaleId}")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<Map<String, Object>> dispatchCustomerShipment(
            @PathVariable Long id,
            @PathVariable Long onlineSaleId,
            @RequestBody(required = false) Map<String, String> body)
            throws ResourceNotFoundException, BusinessException {
        Map<String, String> payload = body != null ? body : Map.of();
        return ResponseEntity.ok(customerShipmentDispatchService.dispatchCustomerShipment(id, onlineSaleId, payload));
    }

    @PutMapping("/{id}/cancel-customer-dispatch/{onlineSaleId}")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<?> cancelCustomerDispatch(
            @PathVariable Long id,
            @PathVariable Long onlineSaleId,
            @RequestBody(required = false) Map<String, String> body)
            throws ResourceNotFoundException, BusinessException {
        String reason = body != null ? body.get("reason") : null;
        return ResponseEntity.ok(onlineSaleService.cancelDispatch(onlineSaleId, reason));
    }

    // ==================== WAREHOUSE VIEW ====================

    /**
     * Returns production orders for the warehouse team.
     * Includes dispatch destination info (kiosks or customers).
     */
    @GetMapping("/warehouse-view")
    @Transactional(readOnly = true)
    public ResponseEntity<List<WarehouseOrderViewResponse>> getWarehouseView(
            @RequestParam(required = false) String status) {

        List<String> statuses = status != null
                ? List.of(status)
                : List.of("PENDING", "IN_PROGRESS", "COMPLETED");

        // Caché corta: la pantalla la pide al abrir y al cambiar de fecha. Se invalida con escrituras de órdenes,
        // tareas, envíos y ventas (OnlineSalesCacheInvalidator).
        List<WarehouseOrderViewResponse> responses = onlineSalesReadCache.warehouse(
                com.fossiles.fossilescorebackend.application.service.OnlineSalesReadCache.key("warehouse-view", String.join(",", statuses)),
                () -> productionOrderRepository.findByStatusIn(statuses).stream()
                        .map(warehouseOrderViewAssembler::toWarehouseView)
                        .collect(Collectors.toList()));

        return ResponseEntity.ok(responses);
    }

    @GetMapping("/{id}/warehouse-workspace")
    public ResponseEntity<WarehouseWorkspaceResponse> getWarehouseWorkspace(@PathVariable Long id)
            throws ResourceNotFoundException {
        return ResponseEntity.ok(productionOrderWarehouseUnitService.getWorkspace(id));
    }

    @PutMapping("/{id}/warehouse-units/receipt")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<Map<String, Object>> updateWarehouseUnitsReceipt(
            @PathVariable Long id,
            @RequestBody WarehouseUnitReceiptRequest request)
            throws ResourceNotFoundException, BusinessException {
        return ResponseEntity.ok(productionOrderWarehouseUnitService.updateUnitsReceipt(id, request));
    }

    @PostMapping("/{id}/warehouse-receipt/close")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<Map<String, Object>> closeWarehouseReceipt(@PathVariable Long id)
            throws ResourceNotFoundException, BusinessException {
        return ResponseEntity.ok(productionOrderWarehouseUnitService.closeWarehouseReceipt(id));
    }

    // ==================== MATERIAL CONSUMPTION ====================

    @PostMapping("/{id}/consume-materials")
    @Transactional(rollbackFor = Exception.class)
    public ResponseEntity<Map<String, Object>> consumeMaterials(@PathVariable Long id)
            throws ResourceNotFoundException, BusinessException {
        return ResponseEntity.ok(materialConsumptionService.consumeMaterialsForOrder(id));
    }

    @GetMapping("/{id}/validate-materials")
    public ResponseEntity<Map<String, Object>> validateMaterials(@PathVariable Long id)
            throws ResourceNotFoundException {
        return ResponseEntity.ok(materialConsumptionService.validateMaterialAvailability(id));
    }

    @GetMapping("/{id}/consumption-history")
    public ResponseEntity<List<Map<String, Object>>> getConsumptionHistory(@PathVariable Long id) {
        List<MaterialConsumptionEntity> consumptions = materialConsumptionRepository.findByProductionOrderId(id);
        // Materiales en una consulta (antes una por consumo; hay OP con más de 700).
        Map<Long, MaterialEntity> materialsById = byIds(consumptions, MaterialConsumptionEntity::getMaterialId,
                materialRepository::findAllById, MaterialEntity::getId);
        List<Map<String, Object>> result = new ArrayList<>();
        for (MaterialConsumptionEntity c : consumptions) {
            MaterialEntity mat = c.getMaterialId() != null ? materialsById.get(c.getMaterialId()) : null;
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("id", c.getId());
            map.put("materialId", c.getMaterialId());
            map.put("materialName", mat != null ? mat.getName() : "Material #" + c.getMaterialId());
            map.put("quantityConsumed", c.getQuantityConsumed());
            map.put("status", c.getStatus());
            map.put("consumedAt", c.getConsumedAt());
            map.put("notes", c.getNotes());
            result.add(map);
        }
        return ResponseEntity.ok(result);
    }

    // ==================== DASHBOARD & REPORTS ====================

    /**
     * Cuero que piden todas las OP activas: por color, por cuero y por orden (total, entregado, falta).
     *
     * <p>Desde la caché del Dashboard de Producción (hasta 2 min; se suelta con cualquier escritura de órdenes,
     * tareas, cuero, recetas o materiales, ver {@code ProductionCenterCacheInvalidator}).
     */
    @GetMapping("/leather-demand")
    @Transactional(readOnly = true)
    public ResponseEntity<com.fossiles.fossilescorebackend.application.dto.response.ProductionLeatherDemandResponse> getLeatherDemand() {
        return ResponseEntity.ok(productionCenterCache.dashboard("leather-demand", productionLeatherDemandService::report));
    }

    /**
     * KPIs del Dashboard de Producción para un rango. Desde la caché del Dashboard (hasta 2 min, por from/to;
     * sin {@code to} el día de referencia es hoy y entra en la clave).
     */
    @GetMapping("/dashboard-v2")
    @Transactional(readOnly = true)
    public ResponseEntity<ProductionDashboardV2Response> getDashboardV2(
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate to) {
        String key = "dashboard-v2|" + from + "|" + (to != null ? to : "hoy:" + GuatemalaDateTime.today());
        return ResponseEntity.ok(productionCenterCache.dashboard(key, () -> buildDashboardV2(from, to)));
    }

    private ProductionDashboardV2Response buildDashboardV2(java.time.LocalDate from, java.time.LocalDate to) {
        // Sin "from": arranca en el corte post-saneamiento KPI (misma base de eficiencia).
        java.time.LocalDate rangeFrom = from != null
                ? from
                : com.fossiles.fossilescorebackend.infrastructure.util.ProductionPlanningConstants.KPI_EFFICIENCY_FROM;
        java.time.LocalDate rangeTo = to != null ? to : java.time.LocalDate.of(2099, 12, 31);
        java.time.LocalDate referenceDay = to != null ? to : GuatemalaDateTime.today();

        // Filtro en DB (evita findAll de OP / tareas / ítems).
        List<ProductionOrderEntity> scopedOrders = productionOrderRepository.findForDashboardDateRange(rangeFrom, rangeTo);
        List<TaskEntity> scopedTasks = taskRepository.findForDashboardDateRange(rangeFrom, rangeTo);

        Set<Long> activeOrderIds = scopedOrders.stream()
                .filter(order -> isActiveOrder(order.getStatus()))
                .map(ProductionOrderEntity::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        List<ProductionOrderItemEntity> scopedItems = activeOrderIds.isEmpty()
                ? List.of()
                : productionOrderItemRepository.findByProductionOrderIdIn(activeOrderIds);

        // Incluye las tareas anfitrionas: una OPL metida como extra en la tarea de otra orden no es «Sin tareas».
        Map<Long, List<TaskEntity>> tasksByOrder =
                productionOrderTaskLinkService.tasksByOrder(activeOrderIds, scopedTasks);
        Map<Long, List<ProductionOrderItemEntity>> itemsByOrder = scopedItems.stream()
                .filter(item -> item.getProductionOrderId() != null)
                .collect(Collectors.groupingBy(ProductionOrderItemEntity::getProductionOrderId));

        int activeDeskCount = 9;
        try {
            activeDeskCount = Math.max(1, productionDeskCountService.getDay(referenceDay).getNumDesks());
        } catch (BusinessException ignored) {
            // fallback 9 mesas de producción
        }

        ProductionDashboardV2Response.ExecutiveSummary summary = buildExecutiveSummary(scopedOrders, referenceDay);
        ProductionDashboardV2Response.TaskSummary taskSummary = buildTaskSummary(scopedTasks, referenceDay);
        ProductionDashboardV2Response.ProductionSummary production = buildProductionSummary(scopedTasks);

        ProductionDashboardV2Response response = ProductionDashboardV2Response.builder()
                .from(from != null ? from : rangeFrom)
                .to(to)
                .referenceDate(referenceDay)
                .summary(summary)
                .production(production)
                .tasks(taskSummary)
                .desks(buildDeskSummaries(scopedTasks, referenceDay, activeDeskCount))
                .criticalOrders(buildCriticalOrders(scopedOrders, tasksByOrder, itemsByOrder, referenceDay))
                .productStages(buildProductStages(scopedTasks))
                .build();

        return response;
    }

    @GetMapping("/dashboard-stats")
    @Transactional(readOnly = true)
    public ResponseEntity<Map<String, Object>> getDashboardStats(
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate to) {
        java.time.LocalDate rangeFrom = from != null ? from : java.time.LocalDate.of(2000, 1, 1);
        java.time.LocalDate rangeTo = to != null ? to : java.time.LocalDate.of(2099, 12, 31);
        java.time.LocalDate referenceDay = to != null ? to : GuatemalaDateTime.today();

        List<ProductionOrderEntity> scopedOrders = productionOrderRepository.findForDashboardDateRange(rangeFrom, rangeTo);
        List<TaskEntity> scopedTasks = taskRepository.findForDashboardDateRange(rangeFrom, rangeTo);

        long totalOrders = scopedOrders.size();
        long pendingOrders = scopedOrders.stream().filter(o -> "PENDING".equals(o.getStatus())).count();
        long inProgressOrders = scopedOrders.stream().filter(o -> "IN_PROGRESS".equals(o.getStatus())).count();
        long inQaOrders = scopedOrders.stream().filter(o -> "IN_QA".equals(o.getStatus())).count();
        long completedOrders = scopedOrders.stream().filter(o -> "COMPLETED".equals(o.getStatus())).count();

        long totalTasks = scopedTasks.size();
        long pendingTasks = scopedTasks.stream().filter(t -> "PENDING".equals(t.getStatus())).count();
        long inProgressTasks = scopedTasks.stream().filter(t -> "IN_PROGRESS".equals(t.getStatus())).count();
        long completedTasks = scopedTasks.stream().filter(t -> "COMPLETED".equals(t.getStatus())).count();

        // Producción del día (usa "to" como día de referencia si viene filtro)
        long todayCompleted = scopedTasks.stream()
                .filter(t -> "COMPLETED".equals(t.getStatus()) && t.getCompletedAt() != null
                        && t.getCompletedAt().toLocalDate().equals(referenceDay))
                .count();
        int todayQuantity = scopedTasks.stream()
                .filter(t -> "COMPLETED".equals(t.getStatus()) && t.getCompletedAt() != null
                        && t.getCompletedAt().toLocalDate().equals(referenceDay))
                .mapToInt(t -> t.getQuantity() != null ? t.getQuantity() : 0)
                .sum();
        int todayPlanned = scopedTasks.stream()
                .filter(t -> t.getScheduledDate() != null && t.getScheduledDate().equals(referenceDay)
                        && !"CANCELLED".equals(t.getStatus()))
                .mapToInt(t -> t.getQuantity() != null ? t.getQuantity() : 0)
                .sum();

        // Tareas con desperdicio
        int totalWaste = scopedTasks.stream()
                .mapToInt(t -> t.getWasteQuantity() != null ? t.getWasteQuantity() : 0)
                .sum();

        // Tiempo promedio de tareas completadas (en minutos)
        double avgDuration = scopedTasks.stream()
                .filter(t -> t.getActualDurationMinutes() != null && t.getActualDurationMinutes() > 0)
                .mapToInt(TaskEntity::getActualDurationMinutes)
                .average().orElse(0);

        long completedTasksWithEstimate = scopedTasks.stream()
                .filter(t -> "COMPLETED".equals(t.getStatus())
                        && t.getEstimatedHours() != null && t.getEstimatedHours() > 0
                        && t.getActualDurationMinutes() != null && t.getActualDurationMinutes() > 0)
                .count();

        long completedTasksOnTime = scopedTasks.stream()
                .filter(t -> "COMPLETED".equals(t.getStatus())
                        && t.getEstimatedHours() != null && t.getEstimatedHours() > 0
                        && t.getActualDurationMinutes() != null && t.getActualDurationMinutes() > 0)
                .filter(t -> t.getActualDurationMinutes() <= Math.round(t.getEstimatedHours() * 60))
                .count();

        // Órdenes atrasadas
        long overdueOrders = scopedOrders.stream()
                .filter(o -> o.getDeliveryDate() != null && o.getDeliveryDate().isBefore(referenceDay)
                        && !"COMPLETED".equals(o.getStatus()) && !"CANCELLED".equals(o.getStatus()))
                .count();

        // Producción por mes (últimos 6 meses o rango seleccionado)
        List<Map<String, Object>> monthlyProduction = new ArrayList<>();
        java.time.LocalDate monthStartBase = from != null ? from.withDayOfMonth(1) : referenceDay.minusMonths(5).withDayOfMonth(1);
        java.time.LocalDate monthEndBase = to != null ? to.withDayOfMonth(1) : referenceDay.withDayOfMonth(1);
        java.time.YearMonth startYm = java.time.YearMonth.from(monthStartBase);
        java.time.YearMonth endYm = java.time.YearMonth.from(monthEndBase);
        while (!startYm.isAfter(endYm)) {
            java.time.LocalDate monthStart = startYm.atDay(1);
            java.time.LocalDate monthEnd = startYm.atEndOfMonth();
            int monthQty = scopedTasks.stream()
                    .filter(t -> "COMPLETED".equals(t.getStatus()) && t.getCompletedAt() != null
                            && !t.getCompletedAt().toLocalDate().isBefore(monthStart)
                            && !t.getCompletedAt().toLocalDate().isAfter(monthEnd))
                    .mapToInt(t -> t.getQuantity() != null ? t.getQuantity() : 0)
                    .sum();
            monthlyProduction.add(Map.of(
                    "month", monthStart.getMonth().toString(),
                    "year", monthStart.getYear(),
                    "quantity", monthQty
            ));
            startYm = startYm.plusMonths(1);
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("totalOrders", totalOrders);
        stats.put("pendingOrders", pendingOrders);
        stats.put("inProgressOrders", inProgressOrders);
        stats.put("inQaOrders", inQaOrders);
        stats.put("completedOrders", completedOrders);
        stats.put("overdueOrders", overdueOrders);
        stats.put("totalTasks", totalTasks);
        stats.put("pendingTasks", pendingTasks);
        stats.put("inProgressTasks", inProgressTasks);
        stats.put("completedTasks", completedTasks);
        stats.put("todayCompletedTasks", todayCompleted);
        stats.put("todayQuantityProduced", todayQuantity);
        stats.put("todayPlannedQuantity", todayPlanned);
        stats.put("totalWaste", totalWaste);
        stats.put("avgTaskDurationMinutes", Math.round(avgDuration));
        stats.put("monthlyProduction", monthlyProduction);
        stats.put("orderCompletionRate", totalOrders > 0 ? Math.round((completedOrders * 100.0 / totalOrders) * 10.0) / 10.0 : 0.0);
        stats.put("taskCompletionRate", totalTasks > 0 ? Math.round((completedTasks * 100.0 / totalTasks) * 10.0) / 10.0 : 0.0);
        int totalProducedInScope = scopedTasks.stream()
                .mapToInt(t -> t.getQuantity() != null ? t.getQuantity() : 0)
                .sum();
        stats.put("wasteRate", totalProducedInScope > 0
                ? Math.round((totalWaste * 100.0 / totalProducedInScope) * 10.0) / 10.0 : 0.0);
        stats.put("onTimeTaskRate", completedTasksWithEstimate > 0
                ? Math.round((completedTasksOnTime * 100.0 / completedTasksWithEstimate) * 10.0) / 10.0 : 0.0);

        return ResponseEntity.ok(stats);
    }

    @GetMapping("/reports")
    public ResponseEntity<Map<String, Object>> getProductionReports(
            @RequestParam(required = false) String type,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate to) {

        if (from == null) from = GuatemalaDateTime.today().minusMonths(1);
        if (to == null) to = GuatemalaDateTime.today();
        if (type == null) type = "daily";

        List<TaskEntity> allTasks = taskRepository.findAll();
        final java.time.LocalDate fFrom = from;
        final java.time.LocalDate fTo = to;

        // Filtrar tareas por rango
        List<TaskEntity> filtered = allTasks.stream()
                .filter(t -> "COMPLETED".equals(t.getStatus()) && t.getCompletedAt() != null
                        && !t.getCompletedAt().toLocalDate().isBefore(fFrom)
                        && !t.getCompletedAt().toLocalDate().isAfter(fTo))
                .toList();

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("type", type);
        report.put("from", from);
        report.put("to", to);
        report.put("totalTasks", filtered.size());
        report.put("totalQuantity", filtered.stream().mapToInt(t -> t.getQuantity() != null ? t.getQuantity() : 0).sum());
        report.put("totalWaste", filtered.stream().mapToInt(t -> t.getWasteQuantity() != null ? t.getWasteQuantity() : 0).sum());
        report.put("wasteRate", filtered.stream().mapToInt(t -> t.getQuantity() != null ? t.getQuantity() : 0).sum() > 0
                ? Math.round((filtered.stream().mapToInt(t -> t.getWasteQuantity() != null ? t.getWasteQuantity() : 0).sum() * 100.0
                / filtered.stream().mapToInt(t -> t.getQuantity() != null ? t.getQuantity() : 0).sum()) * 10.0) / 10.0
                : 0.0);

        switch (type) {
            case "daily" -> {
                Map<String, Map<String, Object>> byDate = new LinkedHashMap<>();
                for (TaskEntity t : filtered) {
                    String date = t.getCompletedAt().toLocalDate().toString();
                    byDate.computeIfAbsent(date, k -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("date", k);
                        m.put("tasks", 0);
                        m.put("quantity", 0);
                        m.put("waste", 0);
                        return m;
                    });
                    Map<String, Object> m = byDate.get(date);
                    m.put("tasks", (int) m.get("tasks") + 1);
                    m.put("quantity", (int) m.get("quantity") + (t.getQuantity() != null ? t.getQuantity() : 0));
                    m.put("waste", (int) m.get("waste") + (t.getWasteQuantity() != null ? t.getWasteQuantity() : 0));
                }
                List<Map<String, Object>> data = new ArrayList<>(byDate.values());
                data.sort(Comparator.comparing(m -> String.valueOf(m.get("date"))));
                report.put("data", data);
            }
            case "product" -> {
                Map<String, Map<String, Object>> byProduct = new LinkedHashMap<>();
                for (TaskEntity t : filtered) {
                    String key = t.getProductName() != null ? t.getProductName() : "Sin producto";
                    byProduct.computeIfAbsent(key, k -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("product", k);
                        m.put("tasks", 0);
                        m.put("quantity", 0);
                        m.put("waste", 0);
                        return m;
                    });
                    Map<String, Object> m = byProduct.get(key);
                    m.put("tasks", (int) m.get("tasks") + 1);
                    m.put("quantity", (int) m.get("quantity") + (t.getQuantity() != null ? t.getQuantity() : 0));
                    m.put("waste", (int) m.get("waste") + (t.getWasteQuantity() != null ? t.getWasteQuantity() : 0));
                }
                List<Map<String, Object>> data = new ArrayList<>(byProduct.values());
                data.sort((a, b) -> Integer.compare((int) b.get("quantity"), (int) a.get("quantity")));
                report.put("data", data);
            }
            case "efficiency" -> {
                List<Map<String, Object>> effData = new ArrayList<>();
                for (TaskEntity t : filtered) {
                    if (t.getEstimatedHours() != null && t.getActualDurationMinutes() != null) {
                        double estimatedMin = t.getEstimatedHours() * 60;
                        double actualMin = t.getActualDurationMinutes();
                        double efficiency = estimatedMin > 0 ? (estimatedMin / actualMin) * 100 : 0;
                        effData.add(Map.of(
                                "taskCode", t.getCode(),
                                "product", t.getProductName() != null ? t.getProductName() : "",
                                "estimatedMinutes", estimatedMin,
                                "actualMinutes", actualMin,
                                "efficiency", Math.round(efficiency)
                        ));
                    }
                }
                effData.sort((a, b) -> Integer.compare((int) b.get("efficiency"), (int) a.get("efficiency")));
                double avgEfficiency = effData.stream()
                        .mapToInt(m -> (int) m.get("efficiency"))
                        .average().orElse(0);
                report.put("avgEfficiency", Math.round(avgEfficiency * 10.0) / 10.0);
                report.put("data", effData);
            }
            case "stage" -> {
                List<ProductionOrderEntity> orders = productionOrderRepository.findAll().stream()
                        .filter(order -> {
                            java.time.LocalDate candidate = order.getStartDate();
                            if (candidate == null && order.getCreatedAt() != null) {
                                candidate = order.getCreatedAt().toLocalDate();
                            }
                            if (candidate == null) return true;
                            return !candidate.isBefore(fFrom) && !candidate.isAfter(fTo);
                        })
                        .toList();

                Map<String, Long> byStatus = new LinkedHashMap<>();
                for (ProductionOrderEntity order : orders) {
                    byStatus.merge(order.getStatus() != null ? order.getStatus() : "UNKNOWN", 1L, Long::sum);
                }
                List<Map<String, Object>> stageData = new ArrayList<>();
                byStatus.forEach((status, count) -> stageData.add(Map.of("status", status, "count", count)));
                stageData.sort((a, b) -> Long.compare((Long) b.get("count"), (Long) a.get("count")));
                report.put("totalOrders", orders.size());
                report.put("data", stageData);
            }
            case "weekly" -> {
                Map<String, Map<String, Object>> byWeek = new LinkedHashMap<>();
                java.time.temporal.WeekFields weekFields = java.time.temporal.WeekFields.ISO;
                for (TaskEntity t : filtered) {
                    java.time.LocalDate d = t.getCompletedAt().toLocalDate();
                    int weekNum = d.get(weekFields.weekOfWeekBasedYear());
                    int yearNum = d.get(weekFields.weekBasedYear());
                    String key = yearNum + "-S" + String.format("%02d", weekNum);
                    byWeek.computeIfAbsent(key, k -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("week", k);
                        m.put("tasks", 0);
                        m.put("quantity", 0);
                        m.put("waste", 0);
                        return m;
                    });
                    Map<String, Object> m = byWeek.get(key);
                    m.put("tasks", (int) m.get("tasks") + 1);
                    m.put("quantity", (int) m.get("quantity") + (t.getQuantity() != null ? t.getQuantity() : 0));
                    m.put("waste", (int) m.get("waste") + (t.getWasteQuantity() != null ? t.getWasteQuantity() : 0));
                }
                List<Map<String, Object>> data = new ArrayList<>(byWeek.values());
                data.sort(Comparator.comparing(m -> String.valueOf(m.get("week"))));
                report.put("data", data);
            }
            case "monthly" -> {
                Map<String, Map<String, Object>> byMonth = new LinkedHashMap<>();
                for (TaskEntity t : filtered) {
                    String key = t.getCompletedAt().toLocalDate().toString().substring(0, 7);
                    byMonth.computeIfAbsent(key, k -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("month", k);
                        m.put("tasks", 0);
                        m.put("quantity", 0);
                        m.put("waste", 0);
                        return m;
                    });
                    Map<String, Object> m = byMonth.get(key);
                    m.put("tasks", (int) m.get("tasks") + 1);
                    m.put("quantity", (int) m.get("quantity") + (t.getQuantity() != null ? t.getQuantity() : 0));
                    m.put("waste", (int) m.get("waste") + (t.getWasteQuantity() != null ? t.getWasteQuantity() : 0));
                }
                List<Map<String, Object>> data = new ArrayList<>(byMonth.values());
                data.sort(Comparator.comparing(m -> String.valueOf(m.get("month"))));
                report.put("data", data);
            }
            case "product-stage" -> {
                List<ProductionOrderEntity> orders = productionOrderRepository.findAll().stream()
                        .filter(order -> {
                            java.time.LocalDate candidate = order.getStartDate();
                            if (candidate == null && order.getCreatedAt() != null) {
                                candidate = order.getCreatedAt().toLocalDate();
                            }
                            if (candidate == null) return true;
                            return !candidate.isBefore(fFrom) && !candidate.isAfter(fTo);
                        })
                        .toList();

                Set<Long> scopedOrderIds = orders.stream()
                        .map(ProductionOrderEntity::getId)
                        .collect(Collectors.toSet());
                Map<Long, String> orderStatusMap = orders.stream()
                        .collect(Collectors.toMap(
                                ProductionOrderEntity::getId,
                                o -> o.getStatus() != null ? o.getStatus() : "UNKNOWN"
                        ));
                Map<Long, String> productNameMap = productRepository.findAll().stream()
                        .collect(Collectors.toMap(ProductEntity::getId, ProductEntity::getName));

                Map<String, Map<String, Object>> byProduct = new LinkedHashMap<>();
                productionOrderItemRepository.findAll().stream()
                        .filter(item -> scopedOrderIds.contains(item.getProductionOrderId()))
                        .forEach(item -> {
                            String productName = item.getProductId() != null
                                    ? productNameMap.getOrDefault(item.getProductId(), "Sin producto")
                                    : "Sin producto";
                            String status = orderStatusMap.getOrDefault(item.getProductionOrderId(), "UNKNOWN");
                            int qty = item.getQuantity() != null ? item.getQuantity() : 0;

                            byProduct.computeIfAbsent(productName, k -> {
                                Map<String, Object> m = new LinkedHashMap<>();
                                m.put("product", k);
                                m.put("pendingQty", 0);
                                m.put("inProgressQty", 0);
                                m.put("completedQty", 0);
                                m.put("totalQty", 0);
                                return m;
                            });
                            Map<String, Object> m = byProduct.get(productName);
                            m.put("totalQty", (int) m.get("totalQty") + qty);
                            if ("PENDING".equals(status)) {
                                m.put("pendingQty", (int) m.get("pendingQty") + qty);
                            } else if ("IN_PROGRESS".equals(status) || "IN_QA".equals(status)) {
                                m.put("inProgressQty", (int) m.get("inProgressQty") + qty);
                            } else if ("COMPLETED".equals(status)) {
                                m.put("completedQty", (int) m.get("completedQty") + qty);
                            }
                        });

                List<Map<String, Object>> data = new ArrayList<>(byProduct.values());
                data.sort((a, b) -> Integer.compare((int) b.get("totalQty"), (int) a.get("totalQty")));
                report.put("totalOrders", orders.size());
                report.put("data", data);
            }
        }

        return ResponseEntity.ok(report);
    }

    /**
     * Productos, colores y materiales ya cargados para armar respuestas de OP. Cada orden carga en una consulta
     * solo los que faltan (antes era una consulta por línea); en los listados se comparte entre todas las órdenes.
     */
    private static final class OrderRefs {
        private final Map<Long, ProductEntity> products = new HashMap<>();
        private final Map<Long, ColorEntity> colors = new HashMap<>();
        private final Map<Long, MaterialEntity> materials = new HashMap<>();
    }

    /** Agrega a {@code cache} los ids que falten, en una consulta; los que no existen quedan en null. */
    private static <E> void loadMissing(Map<Long, E> cache, Collection<Long> ids,
                                        java.util.function.Function<Set<Long>, List<E>> loader,
                                        java.util.function.Function<E, Long> entityId) {
        Set<Long> missing = ids.stream()
                .filter(Objects::nonNull)
                .filter(id -> !cache.containsKey(id))
                .collect(Collectors.toSet());
        if (missing.isEmpty()) {
            return;
        }
        missing.forEach(id -> cache.put(id, null));
        for (E e : loader.apply(missing)) {
            cache.put(entityId.apply(e), e);
        }
    }

    private List<ProductionOrderResponse> toResponses(List<ProductionOrderEntity> orders) {
        OrderRefs refs = new OrderRefs();
        return orders.stream()
                .map(order -> toResponse(order, refs))
                .collect(Collectors.toList());
    }

    private ProductionOrderResponse toResponse(ProductionOrderEntity entity) {
        return toResponse(entity, new OrderRefs());
    }

    private ProductionOrderResponse toResponse(ProductionOrderEntity entity, OrderRefs refs) {
        List<ProductionOrderItemEntity> items = productionOrderItemRepository.findByProductionOrderId(entity.getId());
        OrderMeta meta = parseOrderMeta(entity.getObservations());
        loadMissing(refs.products, items.stream().map(ProductionOrderItemEntity::getProductId).toList(),
                productRepository::findAllById, ProductEntity::getId);
        loadMissing(refs.colors, items.stream().map(ProductionOrderItemEntity::getColorId).toList(),
                colorRepository::findAllById, ColorEntity::getId);
        loadMissing(refs.materials, meta.packingItems.stream().map(item -> item.materialId).toList(),
                materialRepository::findAllById, MaterialEntity::getId);
        Map<Long, ProductEntity> productsById = refs.products;
        Map<Long, ColorEntity> colorsById = refs.colors;
        Map<Long, MaterialEntity> packingMaterialsById = refs.materials;
        
        List<ProductionOrderItemResponse> itemResponses = items.stream()
                .map(item -> {
                    ProductEntity product = item.getProductId() != null ? 
                            productsById.get(item.getProductId()) : null;
                    ColorEntity color = item.getColorId() != null ? 
                            colorsById.get(item.getColorId()) : null;

                    Map<String, Integer> sizes = null;
                    if (item.getSizesData() != null && !item.getSizesData().isEmpty()) {
                        try {
                            sizes = objectMapper.readValue(item.getSizesData(), 
                                    new TypeReference<Map<String, Integer>>() {});
                        } catch (Exception e) {
                            // Si hay error parseando JSON, dejar sizes como null
                        }
                    }

                    Map<String, BigDecimal> unitPrices = null;
                    if (item.getUnitPricesJson() != null && !item.getUnitPricesJson().isEmpty()) {
                        try {
                            unitPrices = objectMapper.readValue(item.getUnitPricesJson(),
                                    new TypeReference<Map<String, BigDecimal>>() {});
                        } catch (Exception e) {
                            // Si hay error parseando JSON, dejar unitPrices como null
                        }
                    }

                    java.math.BigDecimal leatherCons = product != null ? product.getLeatherConsumption() : null;
                    java.math.BigDecimal leatherTotal = null;
                    if (leatherCons != null && item.getQuantity() != null) {
                        leatherTotal = leatherCons.multiply(java.math.BigDecimal.valueOf(item.getQuantity()));
                    }

                    return ProductionOrderItemResponse.builder()
                            .id(item.getId())
                            .productionOrderId(item.getProductionOrderId())
                            .onlineSaleId(item.getOnlineSaleId())
                            .productId(item.getProductId())
                            .productName(product != null ? product.getName() : null)
                            .productCode(product != null ? product.getCode() : null)
                            .colorId(item.getColorId())
                            .colorName(color != null ? color.getName() : null)
                            .brandName(item.getBrandName())
                            .quantity(item.getQuantity())
                            .warehouseReceivedQty(item.getWarehouseReceivedQty())
                            .leatherConsumption(leatherCons)
                            .leatherTotal(leatherTotal)
                            .sizes(sizes)
                            .observations(item.getObservations())
                            .unitPrice(item.getUnitPrice())
                            .unitPrices(unitPrices)
                            .createdAt(item.getCreatedAt())
                            .createdBy(item.getCreatedBy())
                            .updatedAt(item.getUpdatedAt())
                            .updatedBy(item.getUpdatedBy())
                            .build();
                })
                .collect(Collectors.toList());

        ProductionOrderResponse.ProductionOrderResponseBuilder builder = ProductionOrderResponse.builder()
                .id(entity.getId())
                .code(entity.getCode())
                .orderType(entity.getOrderType())
                .customerId(entity.getCustomerId())
                .customerName(entity.getCustomerName())
                .sellerName(entity.getSellerName())
                .startDate(entity.getStartDate())
                .deliveryDate(entity.getDeliveryDate())
                .observations(meta.baseObservations)
                .materialsConsumed(entity.getMaterialsConsumed())
                .materialsConsumedAt(entity.getMaterialsConsumedAt())
                .status(entity.getStatus())
                .distributionId(entity.getDistributionId())
                .schedulingPriority(entity.getSchedulingPriority())
                .shippingCost(meta.shippingCost)
                .packingItems(meta.packingItems.stream().map(item -> {
                    MaterialEntity material = item.materialId != null
                            ? packingMaterialsById.get(item.materialId)
                            : null;
                    return ProductionOrderResponse.PackingItemResponse.builder()
                            .materialId(item.materialId)
                            .quantity(item.quantity)
                            .unitPrice(item.unitPrice)
                            .materialCode(material != null ? material.getSku() : null)
                            .materialName(material != null ? material.getName() : null)
                            .build();
                }).collect(Collectors.toList()))
                .createdAt(entity.getCreatedAt())
                .createdBy(entity.getCreatedBy())
                .updatedAt(entity.getUpdatedAt())
                .updatedBy(entity.getUpdatedBy())
                .vendorShipmentNumber(entity.getVendorShipmentNumber())
                .vendorShipmentVoidedAt(entity.getVendorShipmentVoidedAt())
                .vendorShipmentVoidedBy(entity.getVendorShipmentVoidedBy())
                .items(itemResponses);

        if (entity.getCustomerId() != null) {
            customerRepository.findById(entity.getCustomerId()).ifPresent(c -> {
                builder.customerAddress(c.getAddress());
                builder.customerPhone(c.getPhone());
                builder.customerTaxId(c.getNit());
            });
        }

        List<ProductShipmentResponse> mergedShipments;
        try {
            mergedShipments = productDistributionService.getShipmentsLinkedToProductionOrder(entity.getId());
        } catch (ResourceNotFoundException e) {
            mergedShipments = List.of();
        }
        if (entity.getDistributionId() != null) {
            distributionRepository.findById(entity.getDistributionId()).ifPresent(dist -> {
                builder.distributionNumber(dist.getDistributionNumber());
                builder.distributionDate(dist.getDistributionDate());
            });
        }
        builder.distributionShipments(mergedShipments);

        return builder.build();
    }

    /** Carga en una consulta las entidades referidas por {@code idOf} en {@code rows}, indexadas por id. */
    private static <R, E> Map<Long, E> byIds(Collection<R> rows,
                                             java.util.function.Function<R, Long> idOf,
                                             java.util.function.Function<Set<Long>, List<E>> loader,
                                             java.util.function.Function<E, Long> entityId) {
        Set<Long> ids = rows.stream().map(idOf).filter(Objects::nonNull).collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        return loader.apply(ids).stream()
                .collect(Collectors.toMap(entityId, e -> e, (a, b) -> a));
    }

    private ProductionOrderEntity toEntity(ProductionOrderRequest request) {
        String observations = composeOrderObservations(request.getObservations(), request.getPackingItems(), request.getShippingCost());
        return ProductionOrderEntity.builder()
                .code(request.getCode())
                .orderType(request.getOrderType())
                .customerId(request.getCustomerId())
                .customerName(request.getCustomerName())
                .sellerName(request.getSellerName())
                .startDate(request.getStartDate())
                .deliveryDate(request.getDeliveryDate())
                .observations(observations)
                .distributionId(request.getDistributionId())
                // Status is controlled by workflow (task generation, QA and dispatch), not manually by request.
                .status("PENDING")
                .build();
    }

    private void updateEntity(ProductionOrderEntity entity, ProductionOrderRequest request) {
        if (request.getCode() != null) entity.setCode(request.getCode());
        if (request.getCustomerId() != null) entity.setCustomerId(request.getCustomerId());
        if (request.getCustomerName() != null) entity.setCustomerName(request.getCustomerName());
        if (request.getSellerName() != null) entity.setSellerName(request.getSellerName());
        if (request.getStartDate() != null) entity.setStartDate(request.getStartDate());
        if (request.getDeliveryDate() != null) entity.setDeliveryDate(request.getDeliveryDate());
        OrderMeta existingMeta = parseOrderMeta(entity.getObservations());
        String nextBaseObservations = request.getObservations() != null ? request.getObservations() : existingMeta.baseObservations;
        List<ProductionOrderRequest.PackingItemRequest> nextPackingItems = request.getPackingItems() != null
                ? request.getPackingItems()
                : existingMeta.packingItems.stream()
                        .map(item -> ProductionOrderRequest.PackingItemRequest.builder()
                                .materialId(item.materialId)
                                .quantity(item.quantity)
                                .unitPrice(item.unitPrice)
                                .build())
                        .collect(Collectors.toList());
        BigDecimal nextShippingCost = request.getShippingCost() != null ? request.getShippingCost() : existingMeta.shippingCost;
        entity.setObservations(composeOrderObservations(nextBaseObservations, nextPackingItems, nextShippingCost));
        // Status is not editable from generic update to prevent out-of-flow jumps.
    }

    private String composeOrderObservations(
            String baseObservations,
            List<ProductionOrderRequest.PackingItemRequest> packingItems,
            BigDecimal shippingCost
    ) {
        List<String> lines = new ArrayList<>();
        if (baseObservations != null && !baseObservations.trim().isEmpty()) {
            lines.add(baseObservations.trim());
        }

        List<Map<String, Object>> packingPayload = (packingItems == null ? List.<ProductionOrderRequest.PackingItemRequest>of() : packingItems).stream()
                .filter(item -> item != null && item.getMaterialId() != null
                        && item.getQuantity() != null
                        && item.getQuantity().compareTo(BigDecimal.ZERO) > 0)
                .map(item -> {
                    Map<String, Object> map = new LinkedHashMap<>();
                    map.put("materialId", item.getMaterialId());
                    map.put("quantity", item.getQuantity());
                    map.put("unitPrice", item.getUnitPrice() != null ? item.getUnitPrice() : BigDecimal.ZERO);
                    return map;
                })
                .collect(Collectors.toList());

        try {
            if (!packingPayload.isEmpty()) {
                lines.add(OPV_PACKING_TAG + objectMapper.writeValueAsString(packingPayload));
            }
            if (shippingCost != null && shippingCost.compareTo(BigDecimal.ZERO) >= 0) {
                lines.add(OPV_SHIPPING_TAG + shippingCost);
            }
        } catch (Exception ignored) {
        }
        return lines.stream().filter(Objects::nonNull).collect(Collectors.joining("\n")).trim();
    }

    private OrderMeta parseOrderMeta(String rawObservations) {
        List<String> lines = String.valueOf(rawObservations == null ? "" : rawObservations).lines().collect(Collectors.toList());
        String packingRaw = "";
        String shippingRaw = "";
        List<String> base = new ArrayList<>();
        for (String line : lines) {
            if (line.startsWith(OPV_PACKING_TAG)) {
                packingRaw = line.substring(OPV_PACKING_TAG.length()).trim();
            } else if (line.startsWith(OPV_SHIPPING_TAG)) {
                shippingRaw = line.substring(OPV_SHIPPING_TAG.length()).trim();
            } else {
                base.add(line);
            }
        }

        List<OrderMetaPackingItem> packingItems = new ArrayList<>();
        if (!packingRaw.isEmpty()) {
            try {
                List<Map<String, Object>> parsed = objectMapper.readValue(packingRaw, new TypeReference<List<Map<String, Object>>>() {});
                for (Map<String, Object> item : parsed) {
                    Long materialId = item.get("materialId") == null ? null : Long.valueOf(String.valueOf(item.get("materialId")));
                    BigDecimal quantity = item.get("quantity") == null ? BigDecimal.ZERO : new BigDecimal(String.valueOf(item.get("quantity")));
                    BigDecimal unitPrice = item.get("unitPrice") == null ? BigDecimal.ZERO : new BigDecimal(String.valueOf(item.get("unitPrice")));
                    if (materialId != null && quantity.compareTo(BigDecimal.ZERO) > 0) {
                        packingItems.add(new OrderMetaPackingItem(materialId, quantity, unitPrice));
                    }
                }
            } catch (Exception ignored) {
            }
        }

        BigDecimal shippingCost = BigDecimal.ZERO;
        if (!shippingRaw.isEmpty()) {
            try {
                shippingCost = new BigDecimal(shippingRaw);
            } catch (Exception ignored) {
                shippingCost = BigDecimal.ZERO;
            }
        }
        return new OrderMeta(String.join("\n", base).trim(), shippingCost, packingItems);
    }

    private static class OrderMeta {
        private final String baseObservations;
        private final BigDecimal shippingCost;
        private final List<OrderMetaPackingItem> packingItems;

        private OrderMeta(String baseObservations, BigDecimal shippingCost, List<OrderMetaPackingItem> packingItems) {
            this.baseObservations = baseObservations;
            this.shippingCost = shippingCost;
            this.packingItems = packingItems;
        }
    }

    private static class OrderMetaPackingItem {
        private final Long materialId;
        private final BigDecimal quantity;
        private final BigDecimal unitPrice;

        private OrderMetaPackingItem(Long materialId, BigDecimal quantity, BigDecimal unitPrice) {
            this.materialId = materialId;
            this.quantity = quantity;
            this.unitPrice = unitPrice;
        }
    }

    private java.time.LocalDate resolveOrderDate(ProductionOrderEntity order) {
        if (order.getStartDate() != null) return order.getStartDate();
        if (order.getCreatedAt() != null) return order.getCreatedAt().toLocalDate();
        return null;
    }

    private java.time.LocalDate resolveTaskDate(TaskEntity task) {
        if (task.getScheduledDate() != null) return task.getScheduledDate();
        if (task.getCompletedAt() != null) return task.getCompletedAt().toLocalDate();
        if (task.getCreatedAt() != null) return task.getCreatedAt().toLocalDate();
        return null;
    }

    private boolean isDateInRange(java.time.LocalDate candidate, java.time.LocalDate from, java.time.LocalDate to) {
        return candidate == null || (!candidate.isBefore(from) && !candidate.isAfter(to));
    }

    private ProductionDashboardV2Response.ExecutiveSummary buildExecutiveSummary(
            List<ProductionOrderEntity> orders,
            java.time.LocalDate referenceDay) {
        long pendingOrders = orders.stream().filter(order -> isStatus(order.getStatus(), "PENDING")).count();
        long inProgressOrders = orders.stream().filter(order -> isStatus(order.getStatus(), "IN_PROGRESS")).count();
        long inQaOrders = orders.stream().filter(order -> isStatus(order.getStatus(), "IN_QA")).count();
        long completedOrders = orders.stream().filter(order -> isStatus(order.getStatus(), "COMPLETED")).count();
        long cancelledOrders = orders.stream().filter(order -> isStatus(order.getStatus(), "CANCELLED")).count();
        long activeOrders = orders.stream().filter(order -> isActiveOrder(order.getStatus())).count();
        long overdueOrders = orders.stream()
                .filter(order -> isActiveOrder(order.getStatus()))
                .filter(order -> order.getDeliveryDate() != null && order.getDeliveryDate().isBefore(referenceDay))
                .count();
        long dueTodayOrders = orders.stream()
                .filter(order -> isActiveOrder(order.getStatus()))
                .filter(order -> referenceDay.equals(order.getDeliveryDate()))
                .count();
        long dueTomorrowOrders = orders.stream()
                .filter(order -> isActiveOrder(order.getStatus()))
                .filter(order -> referenceDay.plusDays(1).equals(order.getDeliveryDate()))
                .count();

        return ProductionDashboardV2Response.ExecutiveSummary.builder()
                .totalOrders(orders.size())
                .activeOrders(activeOrders)
                .pendingOrders(pendingOrders)
                .inProgressOrders(inProgressOrders)
                .inQaOrders(inQaOrders)
                .completedOrders(completedOrders)
                .cancelledOrders(cancelledOrders)
                .overdueOrders(overdueOrders)
                .dueTodayOrders(dueTodayOrders)
                .dueTomorrowOrders(dueTomorrowOrders)
                .build();
    }

    private ProductionDashboardV2Response.TaskSummary buildTaskSummary(
            List<TaskEntity> tasks,
            java.time.LocalDate referenceDay) {
        long pendingTasks = tasks.stream().filter(task -> isStatus(task.getStatus(), "PENDING")).count();
        long inProgressTasks = tasks.stream().filter(task -> isInProcessTask(task.getStatus())).count();
        long completedTasks = tasks.stream().filter(task -> isStatus(task.getStatus(), "COMPLETED")).count();
        long cancelledTasks = tasks.stream().filter(task -> isStatus(task.getStatus(), "CANCELLED")).count();
        long actionableTasks = tasks.stream().filter(task -> !isStatus(task.getStatus(), "CANCELLED")).count();
        long unassignedTasks = tasks.stream()
                .filter(task -> isActiveTask(task.getStatus()))
                .filter(task -> task.getDesk() == null || task.getDesk() <= 0)
                .count();
        long overdueTasks = tasks.stream()
                .filter(task -> isActiveTask(task.getStatus()))
                .filter(task -> task.getDeliveryDate() != null && task.getDeliveryDate().isBefore(referenceDay))
                .count();
        long dueTodayTasks = tasks.stream()
                .filter(task -> isActiveTask(task.getStatus()))
                .filter(task -> referenceDay.equals(task.getDeliveryDate()) || referenceDay.equals(task.getScheduledDate()))
                .count();

        return ProductionDashboardV2Response.TaskSummary.builder()
                .totalTasks(tasks.size())
                .pendingTasks(pendingTasks)
                .inProgressTasks(inProgressTasks)
                .completedTasks(completedTasks)
                .cancelledTasks(cancelledTasks)
                .unassignedTasks(unassignedTasks)
                .overdueTasks(overdueTasks)
                .dueTodayTasks(dueTodayTasks)
                .completionRate(actionableTasks > 0 ? oneDecimal(completedTasks * 100.0 / actionableTasks) : 0.0)
                .build();
    }

    private ProductionDashboardV2Response.ProductionSummary buildProductionSummary(List<TaskEntity> tasks) {
        List<TaskEntity> actionableTasks = tasks.stream()
                .filter(task -> !isStatus(task.getStatus(), "CANCELLED"))
                .toList();
        int pendingUnits = actionableTasks.stream()
                .filter(task -> isStatus(task.getStatus(), "PENDING"))
                .mapToInt(this::safeTaskQuantity)
                .sum();
        int inProgressUnits = actionableTasks.stream()
                .filter(task -> isInProcessTask(task.getStatus()))
                .mapToInt(this::safeTaskQuantity)
                .sum();
        int completedUnits = actionableTasks.stream()
                .filter(task -> isStatus(task.getStatus(), "COMPLETED"))
                .mapToInt(this::safeTaskQuantity)
                .sum();
        int plannedUnits = pendingUnits + inProgressUnits + completedUnits;
        int wasteUnits = actionableTasks.stream()
                .mapToInt(task -> task.getWasteQuantity() != null ? task.getWasteQuantity() : 0)
                .sum();
        List<TaskEntity> completedWithTime = actionableTasks.stream()
                .filter(task -> isStatus(task.getStatus(), "COMPLETED"))
                .filter(task -> task.getEstimatedHours() != null && task.getEstimatedHours() > 0)
                .filter(task -> task.getActualDurationMinutes() != null && task.getActualDurationMinutes() > 0)
                .toList();
        long onTime = completedWithTime.stream()
                .filter(task -> task.getActualDurationMinutes() <= Math.round(task.getEstimatedHours() * 60))
                .count();

        return ProductionDashboardV2Response.ProductionSummary.builder()
                .plannedUnits(plannedUnits)
                .pendingUnits(pendingUnits)
                .inProgressUnits(inProgressUnits)
                .completedUnits(completedUnits)
                .wasteUnits(wasteUnits)
                .completionRate(plannedUnits > 0 ? oneDecimal(completedUnits * 100.0 / plannedUnits) : 0.0)
                .wasteRate(plannedUnits > 0 ? oneDecimal(wasteUnits * 100.0 / plannedUnits) : 0.0)
                .onTimeTaskRate(!completedWithTime.isEmpty() ? oneDecimal(onTime * 100.0 / completedWithTime.size()) : 0.0)
                .completedTasksWithTime(completedWithTime.size())
                .completedTasksOnTime(onTime)
                .build();
    }

    private List<ProductionDashboardV2Response.DeskSummary> buildDeskSummaries(
            List<TaskEntity> tasks,
            java.time.LocalDate referenceDay,
            int activeDeskCount) {
        Map<Integer, List<TaskEntity>> byDesk = new HashMap<>();
        tasks.stream()
                .filter(task -> !isStatus(task.getStatus(), "CANCELLED"))
                .forEach(task -> byDesk.computeIfAbsent(task.getDesk(), ignored -> new ArrayList<>()).add(task));

        return byDesk.entrySet().stream()
                .map(entry -> buildDeskSummary(entry.getKey(), entry.getValue(), referenceDay, activeDeskCount))
                .sorted(Comparator
                        .comparing((ProductionDashboardV2Response.DeskSummary desk) -> desk.getDesk() == null)
                        .thenComparing(desk -> desk.getDesk() == null ? Integer.MAX_VALUE : desk.getDesk()))
                .toList();
    }

    private ProductionDashboardV2Response.DeskSummary buildDeskSummary(
            Integer desk,
            List<TaskEntity> tasks,
            java.time.LocalDate referenceDay,
            int activeDeskCount) {
        long pending = tasks.stream().filter(task -> isStatus(task.getStatus(), "PENDING")).count();
        long inProgress = tasks.stream().filter(task -> isInProcessTask(task.getStatus())).count();
        long completed = tasks.stream().filter(task -> isStatus(task.getStatus(), "COMPLETED")).count();
        int plannedUnits = tasks.stream().mapToInt(this::safeTaskQuantity).sum();
        int completedUnits = tasks.stream()
                .filter(task -> isStatus(task.getStatus(), "COMPLETED"))
                .mapToInt(this::safeTaskQuantity)
                .sum();
        // Eficiencia: mesas activas 1..N (incluye OPC/cinchos si cayeron en mesa del centro).
        boolean productionDesk = desk != null && desk >= 1 && desk <= activeDeskCount;
        List<TaskEntity> completedWithTime = productionDesk
                ? tasks.stream()
                .filter(task -> isStatus(task.getStatus(), "COMPLETED"))
                .filter(task -> task.getEstimatedHours() != null && task.getEstimatedHours() > 0)
                .filter(task -> task.getActualDurationMinutes() != null && task.getActualDurationMinutes() > 0)
                .toList()
                : List.of();
        double avgEstimated = completedWithTime.stream()
                .mapToDouble(task -> task.getEstimatedHours() * 60)
                .average()
                .orElse(0);
        double avgActual = completedWithTime.stream()
                .mapToInt(TaskEntity::getActualDurationMinutes)
                .average()
                .orElse(0);
        double efficiency = avgActual > 0 ? oneDecimal(avgEstimated * 100.0 / avgActual) : 0.0;
        boolean hasOverdue = tasks.stream()
                .filter(task -> isActiveTask(task.getStatus()))
                .anyMatch(task -> task.getDeliveryDate() != null && task.getDeliveryDate().isBefore(referenceDay));

        return ProductionDashboardV2Response.DeskSummary.builder()
                .desk(desk)
                .totalTasks(tasks.size())
                .pendingTasks(pending)
                .inProgressTasks(inProgress)
                .completedTasks(completed)
                .plannedUnits(plannedUnits)
                .completedUnits(completedUnits)
                .completionRate(plannedUnits > 0 ? oneDecimal(completedUnits * 100.0 / plannedUnits) : 0.0)
                .efficiencyRate(efficiency)
                .avgEstimatedMinutes((int) Math.round(avgEstimated))
                .avgActualMinutes((int) Math.round(avgActual))
                .health(hasOverdue ? "AT_RISK" : (pending + inProgress > 0 ? "ACTIVE" : "OK"))
                .build();
    }

    private List<ProductionDashboardV2Response.CriticalOrder> buildCriticalOrders(
            List<ProductionOrderEntity> orders,
            Map<Long, List<TaskEntity>> tasksByOrder,
            Map<Long, List<ProductionOrderItemEntity>> itemsByOrder,
            java.time.LocalDate referenceDay) {
        return orders.stream()
                .filter(order -> isActiveOrder(order.getStatus()))
                .map(order -> buildCriticalOrder(order,
                        tasksByOrder.getOrDefault(order.getId(), List.of()),
                        itemsByOrder.getOrDefault(order.getId(), List.of()),
                        referenceDay))
                .filter(order -> !order.getReasons().isEmpty())
                .sorted(Comparator
                        .comparing((ProductionDashboardV2Response.CriticalOrder order) -> !order.isOverdue())
                        .thenComparing(order -> !order.isDueToday())
                        .thenComparing(order -> !order.isMaterialsPending())
                        .thenComparing(ProductionDashboardV2Response.CriticalOrder::getDeliveryDate, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(20)
                .toList();
    }

    private ProductionDashboardV2Response.CriticalOrder buildCriticalOrder(
            ProductionOrderEntity order,
            List<TaskEntity> tasks,
            List<ProductionOrderItemEntity> items,
            java.time.LocalDate referenceDay) {
        boolean overdue = order.getDeliveryDate() != null && order.getDeliveryDate().isBefore(referenceDay);
        boolean dueToday = referenceDay.equals(order.getDeliveryDate());
        boolean dueTomorrow = referenceDay.plusDays(1).equals(order.getDeliveryDate());
        boolean withoutTasks = tasks.isEmpty();
        boolean materialsPending = !Boolean.TRUE.equals(order.getMaterialsConsumed())
                || tasks.stream()
                .filter(task -> isActiveTask(task.getStatus()))
                .anyMatch(task -> !Boolean.TRUE.equals(task.getMaterialsDelivered()));
        int plannedUnits = items.stream().mapToInt(this::totalOrderItemQuantity).sum();
        int completedUnits = items.stream()
                .mapToInt(item -> item.getWarehouseReceivedQty() != null ? Math.max(item.getWarehouseReceivedQty(), 0) : 0)
                .sum();
        long pendingTasks = tasks.stream().filter(task -> isStatus(task.getStatus(), "PENDING")).count();
        long inProgressTasks = tasks.stream().filter(task -> isInProcessTask(task.getStatus())).count();
        long completedTasks = tasks.stream().filter(task -> isStatus(task.getStatus(), "COMPLETED")).count();

        List<String> reasons = new ArrayList<>();
        if (overdue) reasons.add("Vencida");
        if (dueToday) reasons.add("Vence hoy");
        if (dueTomorrow) reasons.add("Vence mañana");
        if (withoutTasks) reasons.add("Sin tareas");
        if (materialsPending) reasons.add("Materiales pendientes");

        return ProductionDashboardV2Response.CriticalOrder.builder()
                .id(order.getId())
                .code(order.getCode())
                .orderType(order.getOrderType())
                .status(order.getStatus())
                .startDate(order.getStartDate())
                .deliveryDate(order.getDeliveryDate())
                .customerName(order.getCustomerName())
                .totalTasks(tasks.size())
                .pendingTasks(pendingTasks)
                .inProgressTasks(inProgressTasks)
                .completedTasks(completedTasks)
                .overdue(overdue)
                .dueToday(dueToday)
                .dueTomorrow(dueTomorrow)
                .withoutTasks(withoutTasks)
                .materialsPending(materialsPending)
                .plannedUnits(plannedUnits)
                .completedUnits(completedUnits)
                .completionRate(plannedUnits > 0 ? oneDecimal(completedUnits * 100.0 / plannedUnits) : 0.0)
                .reasons(reasons)
                .build();
    }

    private List<ProductionDashboardV2Response.ProductStageSummary> buildProductStages(List<TaskEntity> tasks) {
        Map<Long, TaskEntity> tasksById = tasks.stream()
                .filter(task -> task.getId() != null)
                .collect(Collectors.toMap(TaskEntity::getId, task -> task, (first, ignored) -> first));
        List<TaskItemEntity> taskItems = tasksById.isEmpty() ? List.of() : taskItemRepository.findByTaskIdIn(new ArrayList<>(tasksById.keySet()));
        Set<Long> taskIdsWithItems = taskItems.stream()
                .map(TaskItemEntity::getTaskId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<String, ProductStageAccumulator> byProduct = new LinkedHashMap<>();

        for (TaskItemEntity item : taskItems) {
            TaskEntity task = tasksById.get(item.getTaskId());
            if (task == null || isStatus(task.getStatus(), "CANCELLED")) continue;
            ProductStageAccumulator accumulator = byProduct.computeIfAbsent(productStageKey(item.getProductId(), item.getProductCode(), item.getProductName()),
                    ignored -> new ProductStageAccumulator(item.getProductId(), item.getProductCode(), item.getProductName()));
            accumulator.add(task.getStatus(), item.getQuantity() != null ? Math.max(item.getQuantity(), 0) : 0);
        }

        tasks.stream()
                .filter(task -> task.getId() == null || !taskIdsWithItems.contains(task.getId()))
                .filter(task -> !isStatus(task.getStatus(), "CANCELLED"))
                .forEach(task -> {
                    ProductStageAccumulator accumulator = byProduct.computeIfAbsent(productStageKey(task.getProductId(), task.getProductCode(), task.getProductName()),
                            ignored -> new ProductStageAccumulator(task.getProductId(), task.getProductCode(), task.getProductName()));
                    accumulator.add(task.getStatus(), safeTaskQuantity(task));
                });

        return byProduct.values().stream()
                .map(ProductStageAccumulator::toResponse)
                .sorted(Comparator.comparing(ProductionDashboardV2Response.ProductStageSummary::getTotalUnits).reversed())
                .limit(50)
                .toList();
    }

    private String productStageKey(Long productId, String productCode, String productName) {
        return String.valueOf(productId) + "|" + String.valueOf(productCode) + "|" + String.valueOf(productName);
    }

    private boolean isStatus(String status, String expected) {
        return expected.equals(String.valueOf(status).toUpperCase(Locale.ROOT));
    }

    private boolean isActiveOrder(String status) {
        return !isStatus(status, "COMPLETED") && !isStatus(status, "CANCELLED");
    }

    private boolean isActiveTask(String status) {
        return !isStatus(status, "COMPLETED") && !isStatus(status, "CANCELLED");
    }

    private boolean isInProcessTask(String status) {
        return isStatus(status, "IN_PROGRESS") || isStatus(status, "IN_QA");
    }

    private int safeTaskQuantity(TaskEntity task) {
        return task.getQuantity() != null ? Math.max(task.getQuantity(), 0) : 0;
    }

    private int totalOrderItemQuantity(ProductionOrderItemEntity item) {
        if (item.getSizesData() != null && !item.getSizesData().isBlank()) {
            try {
                Map<String, Integer> sizes = objectMapper.readValue(item.getSizesData(), new TypeReference<Map<String, Integer>>() {});
                int total = sizes.values().stream()
                        .mapToInt(value -> value != null ? Math.max(value, 0) : 0)
                        .sum();
                if (total > 0) return total;
            } catch (Exception ignored) {
                // quantity remains the authoritative fallback for malformed historical JSON.
            }
        }
        return item.getQuantity() != null ? Math.max(item.getQuantity(), 0) : 0;
    }

    private double oneDecimal(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private class ProductStageAccumulator {
        private final Long productId;
        private final String productCode;
        private final String productName;
        private int pendingUnits;
        private int inProgressUnits;
        private int completedUnits;

        private ProductStageAccumulator(Long productId, String productCode, String productName) {
            this.productId = productId;
            this.productCode = productCode;
            this.productName = productName != null && !productName.isBlank() ? productName : "Sin producto";
        }

        private void add(String status, int quantity) {
            if (isStatus(status, "COMPLETED")) {
                completedUnits += quantity;
            } else if (isInProcessTask(status)) {
                inProgressUnits += quantity;
            } else {
                pendingUnits += quantity;
            }
        }

        private ProductionDashboardV2Response.ProductStageSummary toResponse() {
            int total = pendingUnits + inProgressUnits + completedUnits;
            return ProductionDashboardV2Response.ProductStageSummary.builder()
                    .productId(productId)
                    .productCode(productCode)
                    .productName(productName)
                    .pendingUnits(pendingUnits)
                    .inProgressUnits(inProgressUnits)
                    .completedUnits(completedUnits)
                    .totalUnits(total)
                    .completionRate(total > 0 ? oneDecimal(completedUnits * 100.0 / total) : 0.0)
                    .build();
        }
    }

    private boolean isValidOrderType(String orderType) {
        return orderType != null &&
                (isCinchoOrderType(orderType) || orderType.equals("MARCAS") || orderType.equals("OPV") || orderType.equals("NORMAL") || orderType.equals("DISTRIBUTION") || orderType.equals("VENTA_EN_LINEA") || orderType.equals("CLIENTE_KIOSKO") || orderType.equals("INTERNA"));
    }

    private boolean isCinchoOrderType(String orderType) {
        return "CINCHOS".equals(orderType) || "CINCHOS_FOSSILES".equals(orderType) || "CINCHOS_MARCAS".equals(orderType);
    }

    /** OPC / cinchos: por orderType o prefijo de código (OPC-, OPCF-, OPCM-). */
    /** Cinchos con flujo dedicado fuera del centro de producción estándar (por orderType, no por prefijo de código). */
    private boolean isManagedCinchoOrderType(String orderType) {
        return "CINCHOS_FOSSILES".equals(orderType) || "CINCHOS_MARCAS".equals(orderType);
    }

    private boolean isValidManagedCinchoOrderStatus(String status) {
        return "PENDING".equals(status)
                || "IN_PROGRESS".equals(status)
                || "COMPLETED".equals(status)
                || "CANCELLED".equals(status);
    }

    private String normalizeOrderType(String orderType) {
        return String.valueOf(orderType == null ? "" : orderType).trim().toUpperCase();
    }

    private void applyDefaultSchedulingPriority(ProductionOrderEntity entity, String orderType) {
        ProductionOrderPlanPriority.applyDefault(entity, orderType);
    }

    private void validateProductionOrderItemRequest(ProductionOrderItemRequest itemRequest, String orderType)
            throws ResourceNotFoundException, BusinessException {
        ProductEntity product = null;
        if (itemRequest.getProductId() != null) {
            product = productRepository.findById(itemRequest.getProductId())
                    .orElseThrow(() -> new ResourceNotFoundException("Product", itemRequest.getProductId()));
        }
        if (itemRequest.getColorId() != null && !colorRepository.existsById(itemRequest.getColorId())) {
            throw new ResourceNotFoundException("Color", itemRequest.getColorId());
        }
        assertBeltSizesMatchQuantity(product, itemRequest);
        if ("MARCAS".equals(orderType)) {
            String normalizedBrand = normalizeItemBrandName(itemRequest.getBrandName());
            if (normalizedBrand == null) {
                throw new BusinessException("Brand name is required for each item in MARCAS production orders");
            }
            if (!ALLOWED_BRANDS.contains(normalizedBrand)) {
                throw new BusinessException("Invalid brand name. Must be one of: LEVIS, NAUTICA, TOMMY HILFIGER, LACOSTE, ABERCROMBIE, TIMBERLAND");
            }
        }
    }

    private String normalizeItemBrandName(String brandName) {
        String normalizedBrand = String.valueOf(brandName == null ? "" : brandName).trim().toUpperCase();
        return normalizedBrand.isEmpty() ? null : normalizedBrand;
    }

    private String normalizeItemBrandNameForStorage(String orderType, String brandName) {
        return "MARCAS".equals(orderType) ? normalizeItemBrandName(brandName) : null;
    }

    private void applyCustomerFields(
            ProductionOrderEntity entity,
            ProductionOrderRequest request,
            String orderType
    ) {
        boolean kioskDest = Boolean.TRUE.equals(request.getKioskOrder())
                && ("NORMAL".equals(orderType) || isCinchoOrderType(orderType));
        if ("CLIENTE_KIOSKO".equals(orderType) || kioskDest) {
            entity.setCustomerId(null);
            String name = request.getCustomerName() == null ? "" : request.getCustomerName().trim();
            entity.setCustomerName(name.isEmpty() ? null : name);
            return;
        }
        Long customerId = request.getCustomerId() != null ? request.getCustomerId() : entity.getCustomerId();
        applyCustomerMasterFromId(entity, customerId);
    }

    private void applyCustomerMasterFromId(ProductionOrderEntity entity, Long customerId) {
        if (customerId == null) {
            return;
        }
        customerRepository.findById(customerId).ifPresent(c -> {
            entity.setCustomerId(c.getId());
            entity.setCustomerName(c.getName());
        });
    }

    /** OPV vendedor: Luis Felipe (incluye cinchos OPC; correlativo ENVP de envío). */
    private boolean isOpvVendorShipmentFlow(ProductionOrderEntity order) {
        if (order == null) {
            return false;
        }
        String seller = String.valueOf(order.getSellerName() == null ? "" : order.getSellerName()).trim().toUpperCase();
        return seller.contains("LUIS FELIPE");
    }

    private void assertBeltSizesMatchQuantity(ProductEntity product, ProductionOrderItemRequest itemRequest)
            throws BusinessException {
        if (!CinchoProductUtils.tracksSizeBreakdown(product)
                || itemRequest.getSizes() == null
                || itemRequest.getSizes().isEmpty()) {
            return;
        }
        int sum = CinchoSizeKeys.sum(CinchoSizeKeys.aggregate(itemRequest.getSizes()));
        if (itemRequest.getQuantity() == null) {
            // Cinchos capturados solo por talla: la cantidad de la línea es la suma del desglose.
            itemRequest.setQuantity(sum);
            return;
        }
        int quantity = itemRequest.getQuantity();
        if (sum == quantity) {
            return;
        }
        String code = product.getCode() != null && !product.getCode().isBlank()
                ? product.getCode()
                : String.valueOf(product.getId());
        throw new BusinessException(
                "La suma de tallas (" + sum + ") no coincide con la cantidad (" + quantity + ") para " + code);
    }

    private String sizesDataFor(ProductionOrderItemRequest itemRequest) {
        if (itemRequest.getSizes() == null) {
            return null;
        }
        ProductEntity product = itemRequest.getProductId() == null
                ? null
                : productRepository.findById(itemRequest.getProductId()).orElse(null);
        if (CinchoProductUtils.tracksSizeBreakdown(product)) {
            return CinchoSizeKeys.toJson(CinchoSizeKeys.aggregate(itemRequest.getSizes()));
        }
        return convertSizesToJson(itemRequest.getSizes());
    }

    private String convertSizesToJson(Map<String, Integer> sizes) {
        try {
            return objectMapper.writeValueAsString(sizes);
        } catch (Exception e) {
            return null;
        }
    }

    private String convertUnitPricesToJson(Map<String, BigDecimal> unitPrices) {
        if (unitPrices == null || unitPrices.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(unitPrices);
        } catch (Exception e) {
            return null;
        }
    }

    private static String itemPriceMatchKey(Long productId, Long colorId) {
        return String.valueOf(productId) + ":" + (colorId != null ? colorId : "");
    }

    /**
     * Precios para líneas de envío cuyo producto no tiene ítem en la orden (orden sin ítems o migrada): no hay dónde
     * guardarlos en la orden, así que se guardan directo en la línea del envío. Sin esto el precio se perdía en silencio.
     */
    private int applyRequestedPricesToUnmatchedShipmentLines(
            Long productionOrderId,
            List<ProductionOrderItemPricesRequest.ItemPrice> prices,
            List<ProductionOrderItemEntity> orderItems) {
        List<ProductShipmentEntity> shipments = shipmentRepository.findByProductionOrderId(productionOrderId);
        if (shipments == null || shipments.isEmpty() || prices == null) {
            return 0;
        }
        List<Long> shipmentIds = shipments.stream()
                .map(ProductShipmentEntity::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        if (shipmentIds.isEmpty()) {
            return 0;
        }
        Set<Long> productsWithItem = orderItems == null
                ? Set.of()
                : orderItems.stream().map(ProductionOrderItemEntity::getProductId)
                        .filter(Objects::nonNull).collect(Collectors.toSet());
        List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentIdIn(shipmentIds);
        int changed = 0;
        for (ProductShipmentDetailEntity detail : details) {
            if (detail == null || detail.getProductId() == null || productsWithItem.contains(detail.getProductId())) {
                continue;
            }
            ProductionOrderItemPricesRequest.ItemPrice row = null;
            for (ProductionOrderItemPricesRequest.ItemPrice candidate : prices) {
                if (candidate == null || !detail.getProductId().equals(candidate.getProductId())) {
                    continue;
                }
                if (Objects.equals(candidate.getColorId(), detail.getColorId())) {
                    row = candidate;
                    break;
                }
                if (row == null) {
                    row = candidate;
                }
            }
            if (row == null) {
                continue;
            }
            BigDecimal price = null;
            if (row.getUnitPrices() != null && detail.getSizeLabel() != null) {
                String sizeKey = ProductInventorySizesJson.normalizeKey(detail.getSizeLabel());
                for (Map.Entry<String, BigDecimal> entry : row.getUnitPrices().entrySet()) {
                    if (entry.getValue() != null
                            && sizeKey.equals(ProductInventorySizesJson.normalizeKey(entry.getKey()))) {
                        price = entry.getValue();
                        break;
                    }
                }
            }
            if (price == null) {
                price = row.getUnitPrice();
            }
            if (price != null && price.compareTo(BigDecimal.ZERO) > 0
                    && (detail.getUnitPrice() == null || detail.getUnitPrice().compareTo(price) != 0)) {
                detail.setUnitPrice(price);
                changed++;
            }
        }
        if (changed > 0) {
            shipmentDetailRepository.saveAll(details);
        }
        return changed;
    }

    private void syncShipmentDetailUnitPrices(Long productionOrderId, List<ProductionOrderItemEntity> orderItems) {
        if (productionOrderId == null || orderItems == null || orderItems.isEmpty()) {
            return;
        }
        List<ProductShipmentEntity> shipments = shipmentRepository.findByProductionOrderId(productionOrderId);
        if (shipments == null || shipments.isEmpty()) {
            return;
        }
        List<Long> shipmentIds = shipments.stream()
                .map(ProductShipmentEntity::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        if (shipmentIds.isEmpty()) {
            return;
        }
        List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentIdIn(shipmentIds);
        if (details == null || details.isEmpty()) {
            return;
        }
        Map<String, ProductionOrderItemEntity> byKey = new LinkedHashMap<>();
        for (ProductionOrderItemEntity item : orderItems) {
            byKey.putIfAbsent(itemPriceMatchKey(item.getProductId(), item.getColorId()), item);
        }
        ProductionOrderEntity orderForPrice = productionOrderRepository.findById(productionOrderId).orElse(null);
        boolean preferSellerPrice = isOpvVendorShipmentFlow(orderForPrice);
        for (ProductShipmentDetailEntity detail : details) {
            if (detail == null || detail.getProductId() == null) {
                continue;
            }
            ProductionOrderItemEntity matched = byKey.get(itemPriceMatchKey(detail.getProductId(), detail.getColorId()));
            if (matched == null) {
                matched = byKey.values().stream()
                        .filter(item -> detail.getProductId().equals(item.getProductId()))
                        .findFirst()
                        .orElse(null);
            }
            if (matched == null) {
                continue;
            }
            // Revisión de precios en OP: sincroniza a líneas del envío (precio del documento).
            // Catálogo: vendedor solo Luis Felipe; OPCK/OPK usan precio de venta.
            BigDecimal unitPrice = ProductionOrderItemPricing.resolveForSize(
                    matched,
                    detail.getSizeLabel(),
                    productId -> productRepository.findById(productId)
                            .map(p -> {
                                if (preferSellerPrice
                                        && p.getSellerPrice() != null
                                        && p.getSellerPrice().compareTo(BigDecimal.ZERO) > 0) {
                                    return p.getSellerPrice();
                                }
                                if (p.getSalePrice() != null && p.getSalePrice().compareTo(BigDecimal.ZERO) > 0) {
                                    return p.getSalePrice();
                                }
                                return BigDecimal.ZERO;
                            })
                            .orElse(BigDecimal.ZERO));
            if (unitPrice.compareTo(BigDecimal.ZERO) > 0) {
                detail.setUnitPrice(unitPrice);
            }
        }
        shipmentDetailRepository.saveAll(details);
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

