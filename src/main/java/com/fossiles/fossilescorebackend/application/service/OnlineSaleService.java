package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.event.OnlineSaleStateChangedEvent;
import com.fossiles.fossilescorebackend.application.dto.request.OnlineSaleRequest;
import com.fossiles.fossilescorebackend.application.dto.request.OnlineSaleExchangeRequest;
import com.fossiles.fossilescorebackend.application.dto.response.OnlineSaleDailySummaryResponse;
import com.fossiles.fossilescorebackend.application.dto.response.OnlineSaleReturnPrintResponse;
import com.fossiles.fossilescorebackend.application.dto.response.OnlineSaleResponse;
import com.fossiles.fossilescorebackend.application.dto.response.OnlineSaleVoidPreviewResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.service.onlineledger.OnlineLedgerPeriodService;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ColorEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineLedgerPeriodEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleAccountingEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.OnlineSaleAccountingRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleReturnEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleReturnLineEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LocationEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ReturnInventoryEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ColorRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.OnlineSaleItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.OnlineSaleRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.OnlineSaleReturnLineRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.OnlineSaleReturnRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderItemRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ReturnInventoryRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaxInvoiceEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.TaxInvoiceRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(rollbackFor = Exception.class)
public class OnlineSaleService {

    private final OnlineSaleRepository saleRepository;
    private final OnlineSaleItemRepository itemRepository;
    private final ProductRepository productRepository;
    private final ColorRepository colorRepository;
    private final ReturnInventoryRepository returnInventoryRepository;
    private final OnlineSaleReturnRepository onlineSaleReturnRepository;
    private final OnlineSaleReturnLineRepository onlineSaleReturnLineRepository;
    private final SecurityUtil securityUtil;
    private final OnlineSaleShipmentNumberService onlineSaleShipmentNumberService;
    private final OnlineSaleReturnsWarehouseLocator returnsWarehouseLocator;
    private final TaxInvoiceRepository taxInvoiceRepository;
    private final ProductInventoryService productInventoryService;
    private final ProductionOrderItemRepository productionOrderItemRepository;
    private final ProductionOrderRepository productionOrderRepository;
    private final ProductionOrderWarehouseUnitService productionOrderWarehouseUnitService;
    private final OnlineSaleReturnReceptionService returnReceptionService;
    private final OnlineSaleAccountingRepository accountingRepository;
    private final OnlineLedgerPeriodService periodService;
    private final ApplicationEventPublisher eventPublisher;

    private static final Map<String, String> PAYMENT_METHOD_DISPLAY = new LinkedHashMap<>();
    static {
        PAYMENT_METHOD_DISPLAY.put("TRANSFERENCIA_PENDIENTE", "Transferencia Pendiente");
        PAYMENT_METHOD_DISPLAY.put("TRANSFERENCIA_LISTA",     "Transferencia Lista");
        PAYMENT_METHOD_DISPLAY.put("VISALINK_PAGADO",         "Visalink");
        PAYMENT_METHOD_DISPLAY.put("VISALINK_PENDIENTE",      "Visalink Pendiente");
        // Tarjeta física (débito/crédito). Se muestra como TD/TC para distinguirla de Visalink.
        PAYMENT_METHOD_DISPLAY.put("TARJETA_PAGADO",          "TD/TC");
        PAYMENT_METHOD_DISPLAY.put("DEPOSITO_LISTO",          "Depósito Listo");
        PAYMENT_METHOD_DISPLAY.put("DEPOSITO_PENDIENTE",      "Depósito Pendiente");
        PAYMENT_METHOD_DISPLAY.put("CONTRA_ENTREGA",          "Contra Entrega");
        PAYMENT_METHOD_DISPLAY.put("CONTRA_ENTREGA_DEPOSITO", "Contra Entrega Depósito");
    }

    // ─── CRUD ───────────────────────────────────────────────────────

    /**
     * Siguiente número de venta del mes de {@code saleDate} (como la columna «No.» del Excel de ventas: 1, 2, 3…
     * y vuelve a 1 cada mes). Toma el mayor entre «ventas del mes + 1» y «número más alto del mes + 1»: así no repite
     * aunque se haya borrado una venta, y el primer mes del cambio no choca con los números por día que ya existían.
     */
    String nextMonthlySaleNumber(LocalDate saleDate) {
        LocalDate date = saleDate != null ? saleDate : com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime.today();
        LocalDate start = date.withDayOfMonth(1);
        LocalDate end = date.withDayOfMonth(date.lengthOfMonth());
        List<String> numbers = saleRepository.findSaleNumbersBetween(start, end);
        long max = 0;
        for (String n : numbers) {
            if (n == null) continue;
            String t = n.trim();
            if (!t.isEmpty() && t.length() < 10 && t.chars().allMatch(Character::isDigit)) {
                max = Math.max(max, Long.parseLong(t));
            }
        }
        return String.valueOf(Math.max(numbers.size(), max) + 1);
    }

    public OnlineSaleResponse create(OnlineSaleRequest req) {
        return create(req, securityUtil.getCurrentUserId());
    }

    /**
     * Crea la venta a nombre de {@code createdBy} en vez del usuario de la sesión. Lo usan los canales sin
     * usuario (pedidos de la tienda en línea); null deja la venta sin autor.
     */
    public OnlineSaleResponse create(OnlineSaleRequest req, Long createdBy) {
        OnlineSaleEntity entity = mapToEntity(new OnlineSaleEntity(), req);
        // Estado inicial siempre automático al crear desde formulario/API
        entity.setStatus("PENDIENTE");

        // Número correlativo del mes (1, 2, 3… se reinicia cada mes)
        entity.setSaleNumber(nextMonthlySaleNumber(entity.getSaleDate()));
        entity.setCreatedBy(createdBy);

        // Si vienen items, calcular totalAmount a partir de ellos
        List<OnlineSaleRequest.SaleItemRequest> itemReqs = req.getItems();
        boolean hasItems = itemReqs != null && !itemReqs.isEmpty();

        if (hasItems) {
            // netAmount = suma de subtotales (precios sin envío)
            BigDecimal net = BigDecimal.ZERO;
            for (OnlineSaleRequest.SaleItemRequest ir : itemReqs) {
                BigDecimal price = ir.getUnitPrice() != null ? ir.getUnitPrice() : BigDecimal.ZERO;
                int qty = ir.getQuantity() != null ? ir.getQuantity() : 1;
                net = net.add(price.multiply(BigDecimal.valueOf(qty)));
            }
            entity.setNetAmount(net);
            // totalAmount se calcula en @PrePersist: net + shipping (o se fuerza si viene shippingCost custom)
            copyFirstItemToLegacy(entity, itemReqs.get(0));
        } else if (req.getProductId() != null) {
            // Legacy: un solo producto
            enrichWithProductAndColor(entity, req.getProductId(), req.getColorId(), req.getUnitPrice());
            if (entity.getNetAmount() == null && entity.getUnitPrice() != null && entity.getQuantity() != null) {
                entity.setNetAmount(entity.getUnitPrice().multiply(BigDecimal.valueOf(entity.getQuantity())));
            }
        }

        // Si el request trae shippingCost (editable en formulario), respetarlo y recalcular total.
        // Esto evita que @PrePersist lo sobrescriba con la regla fija Q30/Q15.
        if (req.getShippingCost() != null && entity.getNetAmount() != null) {
            entity.setShippingCost(req.getShippingCost());
            entity.setTotalAmount(entity.getNetAmount().add(req.getShippingCost()));
            entity.setSkipAmountCalculation(true);
        }

        OnlineSaleEntity saved = saleRepository.save(entity);

        // Guardar items
        if (hasItems) {
            saveItems(saved.getId(), itemReqs);
            recalculateAmountsFromItems(saved);
            saved = saleRepository.save(saved);
        } else if (req.getProductId() != null) {
            // Crear un item legacy
            saveSingleItemFromLegacy(saved);
        }

        return toResponse(saved);
    }

    public OnlineSaleResponse update(Long id, OnlineSaleRequest req)
            throws ResourceNotFoundException, BusinessException {
        OnlineSaleEntity entity = saleRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Venta no encontrada con id: " + id));

        List<OnlineSaleItemEntity> currentItems = itemRepository.findByOnlineSaleIdOrderByIdAsc(id);
        List<OnlineSaleRequest.SaleItemRequest> itemReqs = req.getItems();
        boolean itemsChanged = itemReqs != null && !itemReqs.isEmpty()
                ? !sameItems(currentItems, entity, itemReqs)
                : legacyItemChanged(entity, req);
        String previousPaymentMethod = entity.getPaymentMethod();
        assertEditable(entity, req, itemsChanged);

        mapToEntity(entity, req);

        // El formulario «Editar» siempre manda los productos: si no cambiaron, no se recrean
        // (recrearlos cambia sus ids y deja colgadas las líneas de la orden de producción).
        boolean hasItems = itemReqs != null && !itemReqs.isEmpty() && itemsChanged;

        if (hasItems) {
            // Borrar items anteriores y recrear
            itemRepository.deleteByOnlineSaleId(id);
            BigDecimal net = BigDecimal.ZERO;
            for (OnlineSaleRequest.SaleItemRequest ir : itemReqs) {
                BigDecimal price = ir.getUnitPrice() != null ? ir.getUnitPrice() : BigDecimal.ZERO;
                int qty = ir.getQuantity() != null ? ir.getQuantity() : 1;
                net = net.add(price.multiply(BigDecimal.valueOf(qty)));
            }
            entity.setNetAmount(net);
            copyFirstItemToLegacy(entity, itemReqs.get(0));
            saveItems(id, itemReqs);
            recalculateAmountsFromItems(entity);
        } else {
            // Actualización parcial (inline edit) — no tocar items
            if (req.getProductId() != null) {
                enrichWithProductAndColor(entity, req.getProductId(), req.getColorId(), req.getUnitPrice());
            }
            // Con ítems multi-línea: recalcular desde online_sale_item (no desde legacy del 1er producto).
            List<OnlineSaleItemEntity> existingItems = itemRepository.findByOnlineSaleIdOrderByIdAsc(id);
            if (existingItems != null && !existingItems.isEmpty()) {
                recalculateAmountsFromItems(entity);
            } else if (entity.getUnitPrice() != null && entity.getQuantity() != null) {
                entity.setNetAmount(entity.getUnitPrice().multiply(BigDecimal.valueOf(entity.getQuantity())));
            }
        }

        // Si el request trae shippingCost, respetarlo y recalcular total.
        if (req.getShippingCost() != null && entity.getNetAmount() != null) {
            entity.setShippingCost(req.getShippingCost());
            entity.setTotalAmount(entity.getNetAmount().add(req.getShippingCost()));
            entity.setSkipAmountCalculation(true);
        } else if (!hasItems && req.getPaymentMethod() != null && entity.getNetAmount() != null
                && isCashOnDelivery(previousPaymentMethod) != isCashOnDelivery(req.getPaymentMethod())) {
            // Forma de pago inline: Q15/Q30 solo si pasa de contra entrega a pagado o al revés;
            // si sigue en el mismo grupo (p. ej. Transferencia pendiente → lista) se respeta el envío guardado.
            entity.setSkipAmountCalculation(false);
            entity.calculateShippingAndNet();
            entity.setSkipAmountCalculation(true);
        }

        entity.setUpdatedBy(securityUtil.getCurrentUserId());
        OnlineSaleEntity saved = saleRepository.save(entity);
        if (saved.getGuideNumber() != null && !saved.getGuideNumber().isBlank()
                && saved.getShippingCarrier() != null && !saved.getShippingCarrier().isBlank()) {
            String prevShipment = saved.getShipmentNumber();
            onlineSaleShipmentNumberService.assignIfMissing(saved);
            if (!Objects.equals(prevShipment, saved.getShipmentNumber())) {
                saved = saleRepository.save(saved);
            }
        }
        return toResponse(saved);
    }

    /**
     * De dónde sale una línea tomada de inventario: la bodega elegida al revisar la venta y, si no se eligió,
     * Devoluciones primero. La otra bodega solo completa lo que falte. Las piezas producidas para la venta no
     * usan esta regla: entran a Bodega PT y salen de ahí.
     */
    static ProductInventoryService.DispatchSource stockLineSource(OnlineSaleItemEntity item) {
        return item != null && OnlineSaleItemEntity.WAREHOUSE_PT.equals(item.getDispatchWarehouse())
                ? ProductInventoryService.DispatchSource.PT_FIRST
                : ProductInventoryService.DispatchSource.RETURNS_FIRST;
    }

    /** Texto para el kardex que explica por qué la línea salió de esa bodega. */
    static String stockLineSourceNote(OnlineSaleItemEntity item) {
        String chosen = item != null ? item.getDispatchWarehouse() : null;
        if (OnlineSaleItemEntity.WAREHOUSE_PT.equals(chosen)) {
            return " · el usuario eligió Bodega PT";
        }
        if (OnlineSaleItemEntity.WAREHOUSE_RETURNS.equals(chosen)) {
            return " · el usuario eligió Devoluciones";
        }
        return " · venta en línea: sale primero de Devoluciones";
    }

    // ─── Qué se puede editar ────────────────────────────────────────

    /** Estados en los que la venta ya salió (o se cerró): productos y fecha ya no cambian. */
    private static final Set<String> STATUS_ALREADY_OUT =
            Set.of("ENVIADO", "ENTREGADO", "DEVOLUCION", "ANULADA", "CANCELADO");

    /**
     * Rechaza cambios que dejarían la venta distinta de lo que ya pasó afuera:
     * <ul>
     *   <li>Venta enviada/entregada/anulada o con piezas ya sacadas de bodega u orden de producción: no cambian productos ni fecha.</li>
     *   <li>Factura FEL certificada: no cambian NIT, productos, envío ni una forma de pago que cambie el envío.</li>
     *   <li>Libro contable con la línea bloqueada o el periodo cerrado: solo contacto, dirección, transporte, red social, guía y observación.</li>
     * </ul>
     * Solo cuenta lo que de verdad cambia: el formulario «Editar» manda todos los campos aunque sean iguales.
     */
    private void assertEditable(OnlineSaleEntity sale, OnlineSaleRequest req, boolean itemsChanged)
            throws BusinessException {
        Long id = sale.getId();
        boolean dateChanged = req.getSaleDate() != null && !req.getSaleDate().equals(sale.getSaleDate());
        boolean paymentChanged = req.getPaymentMethod() != null && sale.getPaymentMethod() != null
                && !req.getPaymentMethod().equalsIgnoreCase(sale.getPaymentMethod());
        boolean paymentChangesShipping = paymentChanged
                && isCashOnDelivery(sale.getPaymentMethod()) != isCashOnDelivery(req.getPaymentMethod());
        boolean nitChanged = req.getInvoiceTaxId() != null
                && !normalizeTaxId(req.getInvoiceTaxId()).equals(normalizeTaxId(sale.getInvoiceTaxId()));
        boolean shippingChanged = req.getShippingCost() != null && sale.getShippingCost() != null
                && req.getShippingCost().compareTo(sale.getShippingCost()) != 0;
        boolean packagingChanged = req.getPackaging() != null
                && !req.getPackaging().equals(Boolean.TRUE.equals(sale.getPackaging()));
        boolean authChanged = req.getPaymentAuthorization() != null
                && !req.getPaymentAuthorization().trim().equals(Objects.toString(sale.getPaymentAuthorization(), "").trim());
        boolean salespersonChanged = req.getSalesperson() != null && sale.getSalesperson() != null
                && !req.getSalesperson().trim().equalsIgnoreCase(sale.getSalesperson().trim());

        // 1. La venta ya salió: productos y fecha quedan como se despacharon.
        String status = Objects.toString(sale.getStatus(), "").toUpperCase(Locale.ROOT);
        if ((itemsChanged || dateChanged) && STATUS_ALREADY_OUT.contains(status)) {
            throw new BusinessException("La venta está «" + status + "»: ya no se pueden cambiar "
                    + (itemsChanged && dateChanged ? "los productos ni la fecha" : itemsChanged ? "los productos" : "la fecha")
                    + ". Use «Cambio», «Devolución» o «Anular envío».");
        }
        if (itemsChanged) {
            if (!productionOrderItemRepository.findByOnlineSaleId(id).isEmpty()) {
                throw new BusinessException("Esta venta ya tiene orden de producción: cambiar los productos aquí no cambia "
                        + "lo que se produce. Corrija primero la línea en la orden de producción.");
            }
            if (productInventoryService.hasNetOutboundForReference(ProductInventoryService.REF_ONLINE_SALE_PREPARE, id)
                    || productInventoryService.hasNetOutboundForReference(ProductInventoryService.MOVEMENT_ONLINE_SALE_DISPATCH, id)) {
                throw new BusinessException("Las piezas de esta venta ya se sacaron de bodega: no se pueden cambiar los productos. "
                        + "Anule la preparación o el envío primero.");
            }
        }

        // 2. Factura FEL certificada: el total y el NIT tienen que seguir cuadrando con la factura.
        Optional<TaxInvoiceEntity> invoice = certifiedInvoice(sale);
        if (invoice.isPresent()) {
            List<String> blocked = new ArrayList<>();
            if (nitChanged) blocked.add("el NIT");
            if (itemsChanged) blocked.add("los productos");
            if (shippingChanged) blocked.add("el envío");
            if (paymentChangesShipping) blocked.add("la forma de pago (cambia el envío de Q15/Q30)");
            if (!blocked.isEmpty()) {
                TaxInvoiceEntity inv = invoice.get();
                String ref = inv.getFelSerie() != null || inv.getFelNumero() != null
                        ? " (" + Objects.toString(inv.getFelSerie(), "") + "-" + Objects.toString(inv.getFelNumero(), "") + ")"
                        : "";
                throw new BusinessException("La venta ya tiene factura FEL certificada" + ref + ": no se puede cambiar "
                        + String.join(", ", blocked) + ". Para corregirlo hay que emitir nota de crédito.");
            }
        }

        // 3. Libro contable: línea bloqueada o periodo cerrado.
        boolean accountingChanged = itemsChanged || dateChanged || paymentChanged || nitChanged || shippingChanged
                || packagingChanged || authChanged || salespersonChanged;
        if (!accountingChanged) {
            return;
        }
        Optional<OnlineSaleAccountingEntity> accounting = accountingRepository.findByOnlineSaleId(id);
        if (accounting.isPresent() && Boolean.TRUE.equals(accounting.get().getLocked())) {
            String by = accounting.get().getLockedByName();
            throw new BusinessException("Esta venta está bloqueada en el libro" + (by == null ? "" : " por " + by)
                    + ". Solo se pueden cambiar contacto, dirección, transporte, red social, guía y observación. "
                    + "Un administrador puede desbloquearla.");
        }
        Optional<OnlineLedgerPeriodEntity> closed = periodService.closedFor(sale.getSaleDate());
        if (closed.isEmpty() && dateChanged) {
            closed = periodService.closedFor(req.getSaleDate());
        }
        if (closed.isPresent()) {
            OnlineLedgerPeriodEntity p = closed.get();
            throw new BusinessException("La venta cae en el periodo «" + p.getLabel() + "» del libro, que está cerrado"
                    + (p.getClosedByName() == null ? "" : " por " + p.getClosedByName())
                    + ". Solo se pueden cambiar contacto, dirección, transporte, red social, guía y observación. "
                    + "Un administrador puede reabrirlo.");
        }
    }

    private Optional<TaxInvoiceEntity> certifiedInvoice(OnlineSaleEntity sale) {
        Optional<TaxInvoiceEntity> invoice = sale.getInvoiceId() != null
                ? taxInvoiceRepository.findById(sale.getInvoiceId())
                : taxInvoiceRepository.findBySourceTypeAndSourceId("ONLINE_SALE", sale.getId());
        return invoice.filter(i -> "CERTIFIED".equalsIgnoreCase(i.getStatus()));
    }

    /** true si los productos del request son los mismos que ya tiene la venta (sin importar el orden). */
    private static boolean sameItems(List<OnlineSaleItemEntity> current, OnlineSaleEntity sale,
                                     List<OnlineSaleRequest.SaleItemRequest> requested) {
        List<String> before = new ArrayList<>();
        if (current != null && !current.isEmpty()) {
            // Sin producto no cuentan: el formulario las descarta y no debe leerse como cambio.
            current.stream().filter(it -> it.getProductId() != null)
                    .forEach(it -> before.add(itemKey(it.getProductId(), it.getColorId(), it.getSize(),
                            it.getQuantity(), it.getUnitPrice())));
        } else if (sale.getProductId() != null) {
            before.add(itemKey(sale.getProductId(), sale.getColorId(), sale.getSize(), sale.getQuantity(), sale.getUnitPrice()));
        }
        List<String> after = new ArrayList<>();
        requested.forEach(it -> after.add(itemKey(it.getProductId(), it.getColorId(), it.getSize(),
                it.getQuantity(), it.getUnitPrice())));
        Collections.sort(before);
        Collections.sort(after);
        return before.equals(after);
    }

    /** Edición parcial con los campos viejos de un solo producto (sin lista de ítems). */
    private static boolean legacyItemChanged(OnlineSaleEntity sale, OnlineSaleRequest req) {
        return (req.getProductId() != null && !req.getProductId().equals(sale.getProductId()))
                || (req.getColorId() != null && !req.getColorId().equals(sale.getColorId()))
                || (req.getSize() != null && !normalizeSize(req.getSize()).equals(normalizeSize(sale.getSize())))
                || (req.getQuantity() != null && !req.getQuantity().equals(sale.getQuantity()))
                || (req.getUnitPrice() != null
                    && (sale.getUnitPrice() == null || req.getUnitPrice().compareTo(sale.getUnitPrice()) != 0));
    }

    private static String itemKey(Long productId, Long colorId, String size, Integer quantity, BigDecimal unitPrice) {
        BigDecimal price = unitPrice == null ? BigDecimal.ZERO : unitPrice;
        return productId + "|" + colorId + "|" + normalizeSize(size) + "|" + (quantity == null ? 1 : quantity)
                + "|" + price.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String normalizeSize(String size) {
        return size == null ? "" : size.trim().toUpperCase(Locale.ROOT);
    }

    private static String normalizeTaxId(String taxId) {
        String t = taxId == null ? "" : taxId.trim().toUpperCase(Locale.ROOT).replace(" ", "");
        return t.isEmpty() || "C/F".equals(t) ? "CF" : t;
    }

    private static boolean isCashOnDelivery(String paymentMethod) {
        return "CONTRA_ENTREGA".equalsIgnoreCase(paymentMethod) || "CONTRA_ENTREGA_DEPOSITO".equalsIgnoreCase(paymentMethod);
    }

    @Transactional(readOnly = true)
    public OnlineSaleResponse getById(Long id) throws ResourceNotFoundException {
        OnlineSaleEntity entity = saleRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Venta no encontrada con id: " + id));
        return toResponse(entity);
    }

    @Transactional(readOnly = true)
    public List<OnlineSaleResponse> getAll() {
        return toResponses(saleRepository.findAll().stream()
                .sorted(Comparator.comparing(OnlineSaleEntity::getSaleDate).reversed()
                        .thenComparing(OnlineSaleEntity::getId))
                .collect(Collectors.toList()));
    }

    public void delete(Long id) throws ResourceNotFoundException, BusinessException {
        if (!saleRepository.existsById(id)) {
            throw new ResourceNotFoundException("Venta no encontrada con id: " + id);
        }
        // Borrarla dejaría su salida de inventario sin venta y la pieza nunca regresaría a Devoluciones.
        if (productInventoryService.hasNetOutboundForReference(ProductInventoryService.REF_ONLINE_SALE_PREPARE, id)
                || productInventoryService.hasNetOutboundForReference(ProductInventoryService.MOVEMENT_ONLINE_SALE_DISPATCH, id)
                || !onlineSaleReturnLineRepository.findByOnlineSaleId(id).isEmpty()
                || !productionOrderItemRepository.findByOnlineSaleId(id).isEmpty()) {
            throw new BusinessException("Esta venta ya movió inventario o tiene orden de producción; no se puede eliminar. "
                    + "Use «Anular», «Anular envío» o «Devolución» para que las piezas regresen a Devoluciones.");
        }
        itemRepository.deleteByOnlineSaleId(id);
        saleRepository.deleteById(id);
        eventPublisher.publishEvent(new com.fossiles.fossilescorebackend.application.event.OnlineSaleDeletedEvent(id));
    }

    // ─── Filtros ────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<OnlineSaleResponse> getByDate(LocalDate date) {
        return toResponses(saleRepository.findBySaleDateOrderByIdAsc(date));
    }

    @Transactional(readOnly = true)
    public List<OnlineSaleResponse> getBySalesperson(String salesperson) {
        return toResponses(saleRepository.findBySalespersonOrderBySaleDateDesc(salesperson));
    }

    @Transactional(readOnly = true)
    public List<OnlineSaleResponse> getByDateAndSalesperson(LocalDate date, String salesperson) {
        return toResponses(saleRepository.findBySaleDateAndSalespersonOrderByIdAsc(date, salesperson));
    }

    @Transactional(readOnly = true)
    public List<OnlineSaleResponse> getByDateRange(LocalDate startDate, LocalDate endDate) {
        return toResponses(saleRepository.findBySaleDateBetweenOrderBySaleDateDesc(startDate, endDate));
    }

    @Transactional(readOnly = true)
    public List<OnlineSaleResponse> getByShipmentNumber(String shipmentNumber) {
        String query = shipmentNumber == null ? "" : shipmentNumber.trim();
        if (query.isEmpty()) {
            return List.of();
        }
        return toResponses(saleRepository.findByShipmentNumberIgnoreCaseOrderBySaleDateDescIdDesc(query));
    }

    @Transactional(readOnly = true)
    public List<OnlineSaleResponse> getEligibleForProduction() {
        return toResponses(saleRepository.findEligibleForProduction());
    }

    @Transactional(readOnly = true)
    public List<OnlineSaleResponse> getEligibleForProduction(LocalDate startDate, LocalDate endDate) {
        if (startDate != null && endDate != null) {
            return toResponses(saleRepository.findEligibleForProductionByDateRange(startDate, endDate));
        }
        return getEligibleForProduction();
    }

    // ─── Resumen Diario ─────────────────────────────────────────────

    @Transactional(readOnly = true)
    public OnlineSaleDailySummaryResponse getDailySummary(LocalDate date) throws BusinessException {
        return getSummaryForDateRange(date, date);
    }

    @Transactional(readOnly = true)
    public OnlineSaleDailySummaryResponse getSummaryForDateRange(LocalDate startDate, LocalDate endDate)
            throws BusinessException {
        LocalDate from = startDate != null ? startDate : endDate;
        LocalDate to = endDate != null ? endDate : startDate;
        if (from == null || to == null) {
            throw new BusinessException("Indique al menos una fecha para el resumen.");
        }
        if (from.isAfter(to)) {
            throw new BusinessException("La fecha inicial no puede ser posterior a la fecha final.");
        }
        List<OnlineSaleEntity> sales = from.equals(to)
                ? saleRepository.findBySaleDateOrderByIdAsc(from)
                : saleRepository.findBySaleDateBetweenOrderBySaleDateDesc(from, to);
        return buildSummaryResponse(from, to, sales);
    }

    private OnlineSaleDailySummaryResponse buildSummaryResponse(
            LocalDate startDate,
            LocalDate endDate,
            List<OnlineSaleEntity> sales) {

        Map<String, List<OnlineSaleEntity>> bySeller = sales.stream()
                .filter(s -> s.getSalesperson() != null)
                .collect(Collectors.groupingBy(OnlineSaleEntity::getSalesperson));

        List<OnlineSaleDailySummaryResponse.SellerSummary> sellerSummaries = bySeller.entrySet().stream()
                .map(e -> OnlineSaleDailySummaryResponse.SellerSummary.builder()
                        .salesperson(e.getKey())
                        .salesCount(e.getValue().size())
                        .totalAmount(e.getValue().stream()
                                .map(s -> s.getTotalAmount() != null ? s.getTotalAmount() : BigDecimal.ZERO)
                                .reduce(BigDecimal.ZERO, BigDecimal::add))
                        .totalNetAmount(e.getValue().stream()
                                .map(s -> s.getNetAmount() != null ? s.getNetAmount() : BigDecimal.ZERO)
                                .reduce(BigDecimal.ZERO, BigDecimal::add))
                        .build())
                .collect(Collectors.toList());

        // Por red social con montos
        List<OnlineSaleDailySummaryResponse.GroupSummary> socialSummaries = sales.stream()
                .filter(s -> s.getSocialNetwork() != null)
                .collect(Collectors.groupingBy(OnlineSaleEntity::getSocialNetwork))
                .entrySet().stream()
                .map(e -> OnlineSaleDailySummaryResponse.GroupSummary.builder()
                        .name(e.getKey())
                        .salesCount(e.getValue().size())
                        .totalAmount(e.getValue().stream()
                                .map(s -> s.getTotalAmount() != null ? s.getTotalAmount() : BigDecimal.ZERO)
                                .reduce(BigDecimal.ZERO, BigDecimal::add))
                        .totalNetAmount(e.getValue().stream()
                                .map(s -> s.getNetAmount() != null ? s.getNetAmount() : BigDecimal.ZERO)
                                .reduce(BigDecimal.ZERO, BigDecimal::add))
                        .build())
                .collect(Collectors.toList());

        // Por forma de pago con montos
        List<OnlineSaleDailySummaryResponse.GroupSummary> paymentSummaries = sales.stream()
                .filter(s -> s.getPaymentMethod() != null)
                .collect(Collectors.groupingBy(s -> PAYMENT_METHOD_DISPLAY.getOrDefault(s.getPaymentMethod(), s.getPaymentMethod())))
                .entrySet().stream()
                .map(e -> OnlineSaleDailySummaryResponse.GroupSummary.builder()
                        .name(e.getKey())
                        .salesCount(e.getValue().size())
                        .totalAmount(e.getValue().stream()
                                .map(s -> s.getTotalAmount() != null ? s.getTotalAmount() : BigDecimal.ZERO)
                                .reduce(BigDecimal.ZERO, BigDecimal::add))
                        .totalNetAmount(e.getValue().stream()
                                .map(s -> s.getNetAmount() != null ? s.getNetAmount() : BigDecimal.ZERO)
                                .reduce(BigDecimal.ZERO, BigDecimal::add))
                        .build())
                .collect(Collectors.toList());

        Map<String, Integer> byStatus = sales.stream()
                .filter(s -> s.getStatus() != null)
                .collect(Collectors.groupingBy(OnlineSaleEntity::getStatus,
                        Collectors.collectingAndThen(Collectors.counting(), Long::intValue)));

        BigDecimal totalAmt = sales.stream()
                .map(s -> s.getTotalAmount() != null ? s.getTotalAmount() : BigDecimal.ZERO)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        BigDecimal totalNet = sales.stream()
                .map(s -> s.getNetAmount() != null ? s.getNetAmount() : BigDecimal.ZERO)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        return OnlineSaleDailySummaryResponse.builder()
                .date(startDate)
                .startDate(startDate)
                .endDate(endDate)
                .totalSalesCount(sales.size())
                .totalAmount(totalAmt)
                .totalNetAmount(totalNet)
                .bySeller(sellerSummaries)
                .bySocialNetwork(socialSummaries)
                .byPaymentMethod(paymentSummaries)
                .byStatus(byStatus)
                .build();
    }

    // ─── Importación masiva ────────────────────────────────────────

    public Map<String, Object> importBatch(List<OnlineSaleRequest> requests) {
        int imported = 0;
        int skipped = 0;
        int errors = 0;
        List<String> errorMessages = new ArrayList<>();

        for (OnlineSaleRequest req : requests) {
            try {
                // Deduplicación: saltar si ya existe venta con mismo número y fecha
                if (req.getSaleNumber() != null && req.getSaleDate() != null
                        && saleRepository.existsBySaleNumberAndSaleDate(req.getSaleNumber(), req.getSaleDate())) {
                    skipped++;
                    continue;
                }

                OnlineSaleEntity entity = mapToEntity(new OnlineSaleEntity(), req);

                // Usar número proporcionado o auto-generar
                if (req.getSaleNumber() != null && !req.getSaleNumber().isBlank()) {
                    entity.setSaleNumber(req.getSaleNumber());
                } else {
                    entity.setSaleNumber(nextMonthlySaleNumber(entity.getSaleDate()));
                }

                // Establecer montos pre-calculados del CSV
                if (req.getShippingCost() != null) entity.setShippingCost(req.getShippingCost());
                if (req.getNetAmount() != null) entity.setNetAmount(req.getNetAmount());
                if (req.getTotalAmount() != null) entity.setTotalAmount(req.getTotalAmount());

                // Mantener importación operativa:
                // no marcar en producción automáticamente y respetar estado del CSV.
                if (entity.getStatus() == null || entity.getStatus().isBlank()) {
                    entity.setStatus("PENDIENTE");
                }

                entity.setCreatedBy(securityUtil.getCurrentUserId());

                // Calcular netAmount a partir de items si no viene
                List<OnlineSaleRequest.SaleItemRequest> items = req.getItems();
                boolean hasItems = items != null && !items.isEmpty();
                if (hasItems && entity.getNetAmount() == null) {
                    BigDecimal net = BigDecimal.ZERO;
                    for (var ir : items) {
                        BigDecimal price = ir.getUnitPrice() != null ? ir.getUnitPrice() : BigDecimal.ZERO;
                        int qty = ir.getQuantity() != null ? ir.getQuantity() : 1;
                        net = net.add(price.multiply(BigDecimal.valueOf(qty)));
                    }
                    entity.setNetAmount(net);
                }

                // Recalcular totalAmount si no viene: net + envío
                if (entity.getTotalAmount() == null && entity.getNetAmount() != null) {
                    BigDecimal ship = entity.getShippingCost() != null ? entity.getShippingCost() : BigDecimal.ZERO;
                    entity.setTotalAmount(entity.getNetAmount().add(ship));
                }

                // Evitar que @PrePersist sobrescriba los montos del CSV
                entity.setSkipAmountCalculation(true);

                OnlineSaleEntity saved = saleRepository.save(entity);

                // Guardar items
                if (hasItems) {
                    saveImportItems(saved.getId(), items);
                    recalculateAmountsFromItems(saved);
                    saved = saleRepository.save(saved);
                }

                imported++;
            } catch (Exception e) {
                errors++;
                errorMessages.add("Fila " + (req.getSaleNumber() != null ? req.getSaleNumber() : "?")
                        + ": " + e.getMessage());
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("imported", imported);
        result.put("skipped", skipped);
        result.put("errors", errors);
        result.put("total", requests.size());
        if (!errorMessages.isEmpty()) {
            result.put("errorMessages", errorMessages.subList(0, Math.min(10, errorMessages.size())));
        }
        return result;
    }

    private void saveImportItems(Long saleId, List<OnlineSaleRequest.SaleItemRequest> itemReqs) {
        for (var ir : itemReqs) {
            OnlineSaleItemEntity item = OnlineSaleItemEntity.builder()
                    .onlineSaleId(saleId)
                    .productId(ir.getProductId())
                    .colorId(ir.getColorId())
                    .size(ir.getSize())
                    .quantity(ir.getQuantity() != null ? ir.getQuantity() : 1)
                    .unitPrice(ir.getUnitPrice() != null ? ir.getUnitPrice() : BigDecimal.ZERO)
                    .build();

            // Resolver producto desde DB o usar nombre directo
            if (ir.getProductId() != null) {
                ProductEntity product = productRepository.findById(ir.getProductId()).orElse(null);
                if (product != null) {
                    item.setProductCode(product.getCode());
                    item.setProductName(product.getName());
                }
            } else {
                item.setProductName(ir.getProductName());
                item.setProductCode(ir.getProductCode());
            }

            // Resolver color desde DB o usar nombre directo
            if (ir.getColorId() != null) {
                ColorEntity color = colorRepository.findById(ir.getColorId()).orElse(null);
                if (color != null) {
                    item.setColorName(color.getName());
                }
            } else if (ir.getColorName() != null) {
                item.setColorName(ir.getColorName());
            }

            itemRepository.save(item);
        }
    }

    // ─── Devolver / Anular ─────────────────────────────────────────

    /**
     * Marcar una venta como DEVOLUCION.
     * Solo permitido si el estado actual es ENVIADO o ENTREGADO.
     * Incrementa stock en la ubicación de devoluciones y crea registros de historial / documento imprimible.
     */
    public OnlineSaleResponse markAsReturn(Long id, String reason, String itemCondition) throws ResourceNotFoundException, BusinessException {
        OnlineSaleEntity sale = saleRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Venta no encontrada con id: " + id));

        if (!"ENVIADO".equals(sale.getStatus()) && !"ENTREGADO".equals(sale.getStatus())) {
            throw new BusinessException("Solo se pueden devolver ventas en estado ENVIADO o ENTREGADO. Estado actual: " + sale.getStatus());
        }

        onlineSaleShipmentNumberService.assignIfMissing(sale);

        LocationEntity returnsLocation = returnsWarehouseLocator.find()
                .orElseThrow(() -> new BusinessException(
                        "No está configurada la ubicación de inventario de devoluciones "
                                + "(active un tipo DEVOLUCION / BODEGA_DEVOLUCIONES en inventory_location_type "
                                + "y cree la ubicación con el mismo código)."));

        String condition = (itemCondition != null && !itemCondition.isBlank()) ? itemCondition : "BUENO";
        // Devoluciones es la primera bodega de despacho: solo entra ahí lo revendible. Lo dañado o
        // usado va a una ubicación aparte que no se despacha.
        if (!"BUENO".equalsIgnoreCase(condition.trim())) {
            returnsLocation = productInventoryService.getOrCreateNonSellableReturnsLocation();
        }
        List<ExchangeLine> lines = linesStillWithCustomer(sale);

        for (ExchangeLine line : lines) {
            OnlineSaleItemEntity source = line.source();
            incrementReturnPhysicalStock(
                    sale,
                    returnsLocation,
                    source.getProductId(),
                    source.getColorId(),
                    source.getSize(),
                    line.quantity(),
                    source.getId());
        }

        sale.setStatus("DEVOLUCION");
        sale.setObservations((sale.getObservations() != null ? sale.getObservations() + " | " : "")
                + "DEVOLUCIÓN: " + (reason != null ? reason : "Sin razón especificada"));
        sale.setUpdatedBy(securityUtil.getCurrentUserId());
        saleRepository.save(sale);
        publishStateChanged(sale, "devolución");

        OnlineSaleReturnEntity header = OnlineSaleReturnEntity.builder()
                .onlineSaleId(id)
                .relatedShipmentNumber(sale.getShipmentNumber())
                .returnReason(reason)
                .itemCondition(condition)
                .createdBy(securityUtil.getCurrentUserId())
                .build();
        OnlineSaleReturnEntity savedHeader = onlineSaleReturnRepository.save(header);

        for (ExchangeLine line : lines) {
            OnlineSaleItemEntity source = line.source();
            onlineSaleReturnLineRepository.save(OnlineSaleReturnLineEntity.builder()
                    .returnId(savedHeader.getId())
                    .productId(source.getProductId())
                    .productCode(source.getProductCode())
                    .productName(source.getProductName())
                    .colorId(source.getColorId())
                    .colorName(source.getColorName())
                    .size(source.getSize())
                    .quantity(line.quantity())
                    .unitPrice(source.getUnitPrice())
                    .build());

            returnInventoryRepository.save(ReturnInventoryEntity.builder()
                    .onlineSaleId(id)
                    .productId(source.getProductId())
                    .productCode(source.getProductCode())
                    .productName(source.getProductName())
                    .colorId(source.getColorId())
                    .colorName(source.getColorName())
                    .size(source.getSize())
                    .quantity(line.quantity())
                    .unitPrice(source.getUnitPrice())
                    .returnDate(GuatemalaDateTime.today())
                    .returnReason(reason)
                    .itemCondition(condition)
                    .createdBy(securityUtil.getCurrentUserId())
                    .build());
        }

        return toResponse(sale);
    }

    /**
     * Lo que el cliente todavía tiene de la venta: lo vendido menos lo que ya regresó o está por
     * recibirse por un CAMBIO. Sin este descuento, devolver una venta que tuvo un cambio acreditaba dos veces la pieza.
     */
    private List<ExchangeLine> linesStillWithCustomer(OnlineSaleEntity sale) {
        Map<String, Integer> alreadyReturned = new HashMap<>(returnedQuantityByLine(sale.getId()));
        List<ExchangeLine> lines = new ArrayList<>();
        for (OnlineSaleItemEntity sold : resolveOriginalSaleLines(sale)) {
            int qty = lineQuantity(sold.getQuantity());
            if (sold.getProductId() != null) {
                String key = exchangeLineKey(sold.getProductId(), sold.getColorId(), sold.getSize());
                int returned = alreadyReturned.getOrDefault(key, 0);
                int used = Math.min(returned, qty);
                if (used > 0) {
                    alreadyReturned.put(key, returned - used);
                    qty -= used;
                }
            }
            if (qty > 0) {
                lines.add(new ExchangeLine(sold, qty));
            }
        }
        return lines;
    }

    /**
     * {@code saleItemId} identifica la línea: sin él, dos líneas del mismo producto y color (p. ej.
     * dos tallas) se tomaban por la misma entrada y la segunda no regresaba a inventario.
     */
    private void incrementReturnPhysicalStock(
            OnlineSaleEntity sale,
            LocationEntity returnsLocation,
            Long productId,
            Long colorId,
            String size,
            Integer quantity,
            Long saleItemId) throws BusinessException {
        if (productId == null) {
            return;
        }
        int q = quantity != null ? quantity : 1;
        if (q <= 0) {
            return;
        }
        String saleRef = sale.getSaleNumber() != null ? sale.getSaleNumber() : String.valueOf(sale.getId());
        String desc = "Devolución venta online #" + saleRef;
        productInventoryService.creditReturnsWithReturnMovement(
                productId,
                returnsLocation.getId(),
                colorId,
                BigDecimal.valueOf(q),
                size,
                "ONLINE_SALE_RETURN",
                sale.getId(),
                sale.getSaleNumber(),
                desc,
                saleItemId);
    }

    /** Por qué no se puede anular la venta en su estado actual; null si se puede. */
    private static String voidBlockReason(OnlineSaleEntity sale) {
        String status = sale.getStatus();
        if ("DEVOLUCION".equals(status)) {
            return "No se puede anular una venta que ya fue devuelta";
        }
        if ("ANULADA".equals(status)) {
            return "La venta ya está anulada";
        }
        if ("ENVIADO".equals(status) || "ENTREGADO".equals(status)) {
            return "La venta ya fue enviada/entregada. Use «Anular envío» (regresa stock a devoluciones) "
                    + "o DEVOLUCIÓN si el cliente devolvió el pedido.";
        }
        return null;
    }

    /** PT o DEVOLUCIONES; vacío = Devoluciones (como siempre). */
    private static boolean voidToFinishedGoods(String destination) throws BusinessException {
        String d = destination == null ? "" : destination.trim().toUpperCase(Locale.ROOT);
        if (d.isEmpty() || OnlineSaleVoidPreviewResponse.DEST_RETURNS.equals(d)) {
            return false;
        }
        if (OnlineSaleVoidPreviewResponse.DEST_FINISHED_GOODS.equals(d)) {
            return true;
        }
        throw new BusinessException("Bodega destino no válida: " + destination + ". Use PT o DEVOLUCIONES.");
    }

    /**
     * Qué pasa con el producto si se anula: qué salió de bodega (y de cuál), qué piezas de la OPL
     * ya se produjeron o recibieron y qué no se ha producido. No cambia nada.
     */
    @Transactional(readOnly = true)
    public OnlineSaleVoidPreviewResponse previewVoid(Long id) throws ResourceNotFoundException, BusinessException {
        OnlineSaleEntity sale = saleRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Venta no encontrada con id: " + id));
        String block = voidBlockReason(sale);

        List<OnlineSaleItemEntity> saleItems = itemRepository.findByOnlineSaleIdOrderByIdAsc(sale.getId());
        Map<Long, OnlineSaleItemEntity> itemsById = new HashMap<>();
        Map<String, OnlineSaleItemEntity> itemsByProductColor = new LinkedHashMap<>();
        for (OnlineSaleItemEntity it : saleItems) {
            itemsById.put(it.getId(), it);
            itemsByProductColor.putIfAbsent(it.getProductId() + "|" + it.getColorId(), it);
        }

        List<OnlineSaleVoidPreviewResponse.Line> lines = new ArrayList<>();
        Map<String, Integer> covered = new HashMap<>();
        int toReturn = 0;
        int notProduced = 0;

        for (String ref : List.of(ProductInventoryService.REF_ONLINE_SALE_PREPARE,
                ProductInventoryService.MOVEMENT_ONLINE_SALE_DISPATCH)) {
            for (ProductInventoryService.NetOutflow o : productInventoryService.netOutflowsByLocation(ref, sale.getId())) {
                int q = o.quantity().setScale(0, RoundingMode.HALF_UP).intValue();
                if (q <= 0) {
                    continue;
                }
                String key = o.productId() + "|" + o.colorId();
                String from = o.locationName() != null ? o.locationName() : "bodega";
                lines.add(voidPreviewLine(itemsByProductColor.get(key), o.productId(), o.colorId(), o.sizeLabel(), q,
                        OnlineSaleVoidPreviewResponse.SITUATION_OUT_OF_WAREHOUSE, from, true,
                        "Ya salió de " + from + " para esta venta."));
                covered.merge(key, q, Integer::sum);
                toReturn += q;
            }
        }

        for (ProductionOrderWarehouseUnitService.SaleProductionLine pl
                : productionOrderWarehouseUnitService.productionStatusForSale(sale.getId())) {
            String op = pl.productionOrderCode() != null ? pl.productionOrderCode() : "OPL";
            String key = pl.productId() + "|" + pl.colorId();
            OnlineSaleItemEntity saleItem = pl.onlineSaleItemId() != null ? itemsById.get(pl.onlineSaleItemId()) : null;
            if (saleItem == null) {
                saleItem = itemsByProductColor.get(key);
            }
            String size = saleItem != null ? saleItem.getSize() : null;
            if (pl.inFinishedGoods() > 0) {
                lines.add(voidPreviewLine(saleItem, pl.productId(), pl.colorId(), size, pl.inFinishedGoods(),
                        OnlineSaleVoidPreviewResponse.SITUATION_IN_FINISHED_GOODS, op, true,
                        "Producida y recibida en Bodega PT, sin despachar."));
                toReturn += pl.inFinishedGoods();
            }
            if (pl.producedNotReceived() > 0) {
                lines.add(voidPreviewLine(saleItem, pl.productId(), pl.colorId(), size, pl.producedNotReceived(),
                        OnlineSaleVoidPreviewResponse.SITUATION_PRODUCED_NOT_RECEIVED, op, true,
                        "Producción ya la terminó; Bodega no la ha recibido. Se recibe al anular."));
                toReturn += pl.producedNotReceived();
            }
            if (pl.inReturns() > 0) {
                lines.add(voidPreviewLine(saleItem, pl.productId(), pl.colorId(), size, pl.inReturns(),
                        OnlineSaleVoidPreviewResponse.SITUATION_IN_RETURNS, op, false,
                        "Ya está en Devoluciones; se queda ahí."));
            }
            int pending = Math.max(0, pl.ordered() - pl.produced());
            if (pending > 0) {
                lines.add(voidPreviewLine(saleItem, pl.productId(), pl.colorId(), size, pending,
                        OnlineSaleVoidPreviewResponse.SITUATION_NOT_PRODUCED, op, false,
                        "Aún no se produce: no mueve inventario."));
                notProduced += pending;
            }
            covered.merge(key, pl.ordered(), Integer::sum);
        }

        for (OnlineSaleItemEntity it : saleItems) {
            int q = it.getQuantity() != null ? it.getQuantity() : 0;
            String key = it.getProductId() + "|" + it.getColorId();
            int already = covered.getOrDefault(key, 0);
            int used = Math.min(already, q);
            covered.put(key, already - used);
            if (q - used > 0) {
                lines.add(voidPreviewLine(it, it.getProductId(), it.getColorId(), it.getSize(), q - used,
                        OnlineSaleVoidPreviewResponse.SITUATION_NO_MOVEMENT, null, false,
                        "No salió de bodega ni está en producción: solo se anula."));
            }
        }

        StringBuilder summary = new StringBuilder();
        if (toReturn > 0) {
            summary.append(toReturn).append(toReturn == 1 ? " pieza existe" : " piezas existen")
                    .append(" físicamente y regresa").append(toReturn == 1 ? "" : "n")
                    .append(" a la bodega que elija (Bodega PT o Devoluciones).");
        }
        if (notProduced > 0) {
            if (summary.length() > 0) {
                summary.append(' ');
            }
            summary.append(notProduced).append(notProduced == 1 ? " pieza aún no se produce" : " piezas aún no se producen")
                    .append(": no mueve inventario. Si producción la termina después, al recibirla entra a Devoluciones.");
        }
        if (summary.length() == 0) {
            summary.append("No salió nada de bodega ni se produjo nada: la venta solo se anula.");
        }

        return OnlineSaleVoidPreviewResponse.builder()
                .saleId(sale.getId())
                .saleNumber(sale.getSaleNumber())
                .status(sale.getStatus())
                .canVoid(block == null)
                .blockReason(block)
                .requiresDestination(toReturn > 0)
                .defaultDestination(OnlineSaleVoidPreviewResponse.DEST_RETURNS)
                .unitsToReturn(toReturn)
                .unitsNotProduced(notProduced)
                .summary(summary.toString())
                .lines(lines)
                .build();
    }

    private OnlineSaleVoidPreviewResponse.Line voidPreviewLine(
            OnlineSaleItemEntity saleItem, Long productId, Long colorId, String size, int quantity,
            String situation, String source, boolean returnsToWarehouse, String detail) {
        String code = saleItem != null ? saleItem.getProductCode() : null;
        String name = saleItem != null ? saleItem.getProductName() : null;
        String color = saleItem != null && Objects.equals(saleItem.getColorId(), colorId) ? saleItem.getColorName() : null;
        if ((name == null || code == null) && productId != null) {
            ProductEntity p = productRepository.findById(productId).orElse(null);
            if (p != null) {
                name = name != null ? name : p.getName();
                code = code != null ? code : p.getCode();
            }
        }
        if (color == null && colorId != null) {
            color = colorRepository.findById(colorId).map(ColorEntity::getName).orElse(null);
        }
        return OnlineSaleVoidPreviewResponse.Line.builder()
                .productCode(code)
                .productName(name)
                .colorName(color)
                .size(size)
                .quantity(quantity)
                .situation(situation)
                .source(source)
                .returnsToWarehouse(returnsToWarehouse)
                .detail(detail)
                .build();
    }

    /**
     * Marcar una venta como ANULADA. Lo que ya existe físicamente (salió de bodega, está en Bodega PT o
     * producción ya lo terminó) regresa a Devoluciones.
     * ENVIADO/ENTREGADO: use {@link #cancelDispatch} o {@link #markAsReturn}.
     */
    @Transactional(rollbackFor = Exception.class)
    public OnlineSaleResponse markAsVoid(Long id, String reason) throws ResourceNotFoundException, BusinessException {
        return markAsVoid(id, reason, null);
    }

    /**
     * Igual que {@link #markAsVoid(Long, String)}, pero quien anula elige a qué bodega regresa el producto:
     * {@code PT} (Bodega PT, vuelve a estar disponible para vender) o {@code DEVOLUCIONES} (por defecto).
     * Lo que aún no se produce no mueve inventario.
     */
    @Transactional(rollbackFor = Exception.class)
    public OnlineSaleResponse markAsVoid(Long id, String reason, String destination)
            throws ResourceNotFoundException, BusinessException {
        OnlineSaleEntity sale = saleRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Venta no encontrada con id: " + id));

        String block = voidBlockReason(sale);
        if (block != null) {
            throw new BusinessException(block);
        }
        boolean toPt = voidToFinishedGoods(destination);
        LocationEntity target = toPt ? productInventoryService.getBodegaPtLocation() : requireReturnsLocation();

        restoreOnlineSaleStock(sale, "Anulación venta online", false, target);
        String saleRef = sale.getSaleNumber() != null ? sale.getSaleNumber() : String.valueOf(sale.getId());
        if (!toPt) {
            // Piezas de su OPL que ya están en Bodega PT: nadie las va a despachar, pasan a Devoluciones.
            // Si eligieron Bodega PT, se quedan donde están.
            productionOrderWarehouseUnitService.moveReceivedUnitsToReturns(
                    sale.getId(), saleRef, "Anulación venta online #" + saleRef + " → bodega devoluciones");
        }

        sale.setStatus("ANULADA");
        sale.setObservations((sale.getObservations() != null ? sale.getObservations() + " | " : "")
                + "ANULADA: " + (reason != null ? reason : "Sin razón especificada")
                + (toPt ? " (producto a Bodega PT)" : ""));
        sale.setUpdatedBy(securityUtil.getCurrentUserId());
        saleRepository.save(sale);
        publishStateChanged(sale, "anulación de venta");

        // Lo que producción ya terminó y Bodega no había recibido (lista para despacho): entra a la bodega
        // elegida. Va después de ANULADA para que la recepción no lo deje reservado para la venta.
        productionOrderWarehouseUnitService.receiveProducedUnitsOfClosedSale(sale.getId(), toPt);

        return toResponse(sale);
    }

    /**
     * Anula un despacho ENVIADO (OPL o directo): stock a bodega de devoluciones,
     * limpia marcas de piezas enviadas y deja la venta lista para volver a despachar.
     */
    @Transactional(rollbackFor = Exception.class)
    public OnlineSaleResponse cancelDispatch(Long id, String reason)
            throws ResourceNotFoundException, BusinessException {
        OnlineSaleEntity sale = saleRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Venta no encontrada con id: " + id));

        if (!"ENVIADO".equals(sale.getStatus())) {
            throw new BusinessException(
                    "Solo se puede anular el envío de ventas en estado ENVIADO. Estado actual: " + sale.getStatus());
        }

        // Anular el envío regresa toda la venta a Devoluciones; con un cambio por recibir entraría dos veces.
        if (onlineSaleReturnRepository.existsByOnlineSaleIdAndReceptionStatus(
                id, OnlineSaleReturnEntity.RECEPTION_PENDING)) {
            throw new BusinessException("Esta venta tiene un cambio con producto por recibir. Recíbalo o ciérrelo en "
                    + "«Cambios y devoluciones» antes de anular el envío.");
        }

        restoreOnlineSaleStockToReturns(sale, "Anulación de envío venta online", true);

        String previousStatus = Boolean.TRUE.equals(sale.getInProductionOrder()) ? "EN_PRODUCCION" : "PRODUCIDO";
        sale.setStatus(previousStatus);
        sale.setGuideNumber(null);
        sale.setDispatchedAt(null);
        // Vuelve a la lista de pendientes de la app de bodega.
        sale.setWarehouseScannedAt(null);
        sale.setObservations((sale.getObservations() != null ? sale.getObservations() + " | " : "")
                + "ENVÍO ANULADO: " + (reason != null && !reason.isBlank() ? reason : "Sin razón especificada")
                + " → " + previousStatus);
        sale.setUpdatedBy(securityUtil.getCurrentUserId());
        saleRepository.save(sale);
        publishStateChanged(sale, "anulación de envío");

        clearOnlineSaleShipmentMarksAndReopenOrders(sale.getId());

        return toResponse(sale);
    }

    /** Avisa a conciliación después de guardar (ver ReconciliationSaleStateListener); si ella falla, esta operación no se pierde. */
    private void publishStateChanged(OnlineSaleEntity sale, String source) {
        eventPublisher.publishEvent(OnlineSaleStateChangedEvent.of(List.of(sale.getId()), source));
    }

    private void clearOnlineSaleShipmentMarksAndReopenOrders(Long onlineSaleId) {
        if (onlineSaleId == null) {
            return;
        }
        List<ProductionOrderItemEntity> items = productionOrderItemRepository.findByOnlineSaleId(onlineSaleId);
        if (items == null || items.isEmpty()) {
            return;
        }
        Set<Long> poIds = items.stream()
                .map(ProductionOrderItemEntity::getProductionOrderId)
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        for (Long poId : poIds) {
            productionOrderWarehouseUnitService.clearUnitsShippedForOnlineSale(poId, onlineSaleId);
            productionOrderRepository.findById(poId).ifPresent(po -> {
                if ("COMPLETED".equalsIgnoreCase(String.valueOf(po.getStatus()))) {
                    po.setStatus("IN_PROGRESS");
                    productionOrderRepository.save(po);
                }
            });
        }
    }

    /**
     * Devuelve a bodega de devoluciones lo egresado por PREPARE / DISPATCH de esta venta.
     * Si no hubo baja de inventario (p. ej. OPL despachado sin descontar) y {@code moveFromPtIfNoOutbound},
     * traslada las piezas desde Bodega PT a devoluciones con movimientos TRANSFER_OUT / RETURN.
     */
    private void restoreOnlineSaleStockToReturns(
            OnlineSaleEntity sale, String actionLabel, boolean moveFromPtIfNoOutbound)
            throws BusinessException {
        if (sale == null || sale.getId() == null) {
            return;
        }
        restoreOnlineSaleStock(sale, actionLabel, moveFromPtIfNoOutbound, requireReturnsLocation());
    }

    private LocationEntity requireReturnsLocation() throws BusinessException {
        return returnsWarehouseLocator.find()
                .orElseThrow(() -> new BusinessException(
                        "No está configurada la ubicación de inventario de devoluciones "
                                + "(active un tipo DEVOLUCION / BODEGA_DEVOLUCIONES)."));
    }

    /** Como {@link #restoreOnlineSaleStockToReturns}, pero lo egresado regresa a {@code returnsLocation}. */
    private void restoreOnlineSaleStock(
            OnlineSaleEntity sale, String actionLabel, boolean moveFromPtIfNoOutbound, LocationEntity returnsLocation)
            throws BusinessException {
        if (sale == null || sale.getId() == null) {
            return;
        }
        boolean toReturns = returnsWarehouseLocator.find()
                .map(r -> Objects.equals(r.getId(), returnsLocation.getId()))
                .orElse(false);

        String saleRef = sale.getSaleNumber() != null ? sale.getSaleNumber() : String.valueOf(sale.getId());
        String description = actionLabel + " #" + saleRef + " → "
                + (toReturns ? "bodega devoluciones" : returnsLocation.getName());

        BigDecimal restored = BigDecimal.ZERO;
        boolean hasPrepare = productInventoryService.hasNetOutboundForReference(
                ProductInventoryService.REF_ONLINE_SALE_PREPARE, sale.getId());
        boolean hasDispatch = productInventoryService.hasNetOutboundForReference(
                ProductInventoryService.MOVEMENT_ONLINE_SALE_DISPATCH, sale.getId());

        if (hasPrepare) {
            restored = restored.add(productInventoryService.reverseDispatchOutflowsToLocation(
                    ProductInventoryService.REF_ONLINE_SALE_PREPARE,
                    sale.getId(),
                    ProductInventoryService.REF_ONLINE_SALE_PREPARE,
                    returnsLocation.getId(),
                    saleRef,
                    description));
        }
        if (hasDispatch) {
            restored = restored.add(productInventoryService.reverseDispatchOutflowsToLocation(
                    ProductInventoryService.MOVEMENT_ONLINE_SALE_DISPATCH,
                    sale.getId(),
                    ProductInventoryService.MOVEMENT_ONLINE_SALE_DISPATCH,
                    returnsLocation.getId(),
                    saleRef,
                    description));
        }

        if (restored.compareTo(BigDecimal.ZERO) > 0 || !moveFromPtIfNoOutbound || !toReturns) {
            return;
        }

        // Sin egreso PREPARE/DISPATCH: el stock suele seguir en Bodega PT (OPL sin baja).
        List<OnlineSaleItemEntity> items = itemRepository.findByOnlineSaleIdOrderByIdAsc(sale.getId());
        if (items != null && !items.isEmpty()) {
            for (OnlineSaleItemEntity item : items) {
                if (item.getProductId() == null) {
                    continue;
                }
                int q = item.getQuantity() != null ? item.getQuantity() : 1;
                if (q <= 0) {
                    continue;
                }
                productInventoryService.transferFromBodegaPtToReturns(
                        item.getProductId(),
                        item.getColorId(),
                        item.getSize(),
                        BigDecimal.valueOf(q),
                        returnsLocation.getId(),
                        sale.getId(),
                        saleRef,
                        description,
                        item.getId());
            }
        } else if (sale.getProductId() != null) {
            int q = sale.getQuantity() != null ? sale.getQuantity() : 1;
            if (q > 0) {
                productInventoryService.transferFromBodegaPtToReturns(
                        sale.getProductId(),
                        sale.getColorId(),
                        sale.getSize(),
                        BigDecimal.valueOf(q),
                        returnsLocation.getId(),
                        sale.getId(),
                        saleRef,
                        description,
                        null);
            }
        }
    }

    public OnlineSaleResponse registerShipment(Long id, String guideNumber, String shippingCarrier, String observations)
            throws ResourceNotFoundException, BusinessException {
        OnlineSaleEntity sale = saleRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Venta no encontrada con id: " + id));

        if ("DEVOLUCION".equals(sale.getStatus()) || "ANULADA".equals(sale.getStatus()) || "CANCELADO".equals(sale.getStatus())) {
            throw new BusinessException("No se puede registrar envío para una venta en estado " + sale.getStatus());
        }

        boolean hasGuide = guideNumber != null && !guideNumber.isBlank();
        boolean hasCarrier = shippingCarrier != null && !shippingCarrier.isBlank();
        if (hasGuide) {
            sale.setGuideNumber(guideNumber.trim());
        }
        if (hasCarrier) {
            sale.setShippingCarrier(shippingCarrier.trim());
        }
        if (observations != null && !observations.isBlank()) {
            String nextObs = observations.trim();
            sale.setObservations((sale.getObservations() != null && !sale.getObservations().isBlank())
                    ? sale.getObservations() + " | ENVIO_PREP: " + nextObs
                    : "ENVIO_PREP: " + nextObs);
        }

        // Número ENVL y datos de guía/transporte = preparación antes de producción/bodega.
        // No cambia el estado de la venta; ENVIADO solo al despacho real (p. ej. bodega PT).
        if (hasGuide || hasCarrier) {
            onlineSaleShipmentNumberService.assignIfMissing(sale);
        }

        sale.setUpdatedBy(securityUtil.getCurrentUserId());
        saleRepository.save(sale);
        return toResponse(sale);
    }

    /**
     * Crear un CAMBIO (nuevo envío a Q0) relacionado a una venta original.
     * Lo que devuelve el cliente queda POR RECIBIR: entra a inventario cuando bodega confirma que llegó
     * ({@link OnlineSaleReturnReceptionService}), no al registrar, producir ni despachar el cambio. La venta
     * original no cambia de estado.
     */
    @Transactional(rollbackFor = Exception.class)
    public OnlineSaleResponse createExchange(Long originalOnlineSaleId, OnlineSaleExchangeRequest req)
            throws ResourceNotFoundException, BusinessException {
        OnlineSaleEntity original = saleRepository.findById(originalOnlineSaleId)
                .orElseThrow(() -> new ResourceNotFoundException("Online Sale", originalOnlineSaleId));

        String originalStatus = original.getStatus() == null ? "" : original.getStatus().trim();
        if (!"ENVIADO".equals(originalStatus) && !"ENTREGADO".equals(originalStatus)) {
            throw new BusinessException(
                    "Solo se puede cambiar una venta ENVIADO o ENTREGADO. Estado actual: " + original.getStatus());
        }

        List<ExchangeLine> exchangeLines = resolveExchangeLines(original, req);

        onlineSaleShipmentNumberService.assignIfMissing(original);

        if (req != null && req.getTargetOnlineSaleId() != null) {
            OnlineSaleEntity target = addExchangeItemsToExistingShipment(original, req, exchangeLines);
            registerExchangeReturn(original, exchangeLines, req, target.getShipmentNumber());
            return toResponse(target);
        }

        OnlineSaleEntity exchange = new OnlineSaleEntity();
        exchange.setSkipAmountCalculation(true);
        exchange.setStatus("PENDIENTE");
        exchange.setInProductionOrder(false);
        exchange.setProductionOrderId(null);
        exchange.setSaleDate(GuatemalaDateTime.today());

        exchange.setCustomerName(original.getCustomerName());
        exchange.setAddress(original.getAddress());
        exchange.setPhone(original.getPhone());
        exchange.setPhone2(original.getPhone2());
        exchange.setPackaging(original.getPackaging());
        exchange.setInvoiceTaxId(original.getInvoiceTaxId());
        exchange.setSocialNetwork(original.getSocialNetwork());
        exchange.setEmail(original.getEmail());
        exchange.setSalesperson(original.getSalesperson());

        // Pago ya fue realizado en la venta original → este envío es Q0
        exchange.setPaymentMethod(original.getPaymentMethod());
        exchange.setNetAmount(BigDecimal.ZERO);
        exchange.setShippingCost(BigDecimal.ZERO);
        exchange.setTotalAmount(BigDecimal.ZERO);

        if (req != null && req.getShippingCarrier() != null && !req.getShippingCarrier().isBlank()) {
            exchange.setShippingCarrier(req.getShippingCarrier().trim());
        } else {
            exchange.setShippingCarrier(original.getShippingCarrier());
        }
        if (req != null && req.getGuideNumber() != null && !req.getGuideNumber().isBlank()) {
            exchange.setGuideNumber(req.getGuideNumber().trim());
        }

        String baseObs = original.getObservations() != null ? original.getObservations() : "";
        String rel = original.getShipmentNumber() != null ? ("ENVIO_REL=" + original.getShipmentNumber()) : ("VENTA_REL=" + original.getId());
        String changeTag = EXCHANGE_TAG_PREFIX + rel + ")";
        String extra = (req != null && req.getObservations() != null && !req.getObservations().isBlank())
                ? " " + req.getObservations().trim()
                : "";
        exchange.setObservations((baseObs.isBlank() ? "" : baseObs + " | ") + changeTag + extra);

        exchange.setCreatedBy(securityUtil.getCurrentUserId());

        // Número correlativo del mes (igual que create)
        exchange.setSaleNumber(nextMonthlySaleNumber(exchange.getSaleDate()));

        OnlineSaleEntity saved = saleRepository.save(exchange);

        for (ExchangeLine line : exchangeLines) {
            itemRepository.save(buildExchangeShipmentItem(saved.getId(), line));
        }

        onlineSaleShipmentNumberService.assignIfMissing(saved);
        saved.setUpdatedBy(securityUtil.getCurrentUserId());
        saleRepository.save(saved);

        registerExchangeReturn(original, exchangeLines, req, saved.getShipmentNumber());

        return toResponse(saved);
    }

    /**
     * Agrega las líneas del CAMBIO (precio 0) a un envío ya existente, sin crear venta ni ENVL nuevos.
     * Los montos del envío destino no se modifican. Si el envío ya salió (ENVIADO/ENTREGADO) solo se
     * registra el cambio en él: no se re-despacha ni se descuenta inventario de PT.
     */
    private OnlineSaleEntity addExchangeItemsToExistingShipment(
            OnlineSaleEntity original,
            OnlineSaleExchangeRequest req,
            List<ExchangeLine> exchangeLines)
            throws ResourceNotFoundException, BusinessException {
        OnlineSaleEntity target = saleRepository.findById(req.getTargetOnlineSaleId())
                .orElseThrow(() -> new ResourceNotFoundException("Online Sale", req.getTargetOnlineSaleId()));

        String targetStatus = target.getStatus();
        if (List.of("ANULADA", "CANCELADO", "DEVOLUCION").contains(targetStatus)) {
            throw new BusinessException("No se pueden agregar items al envío "
                    + (target.getShipmentNumber() != null ? target.getShipmentNumber() : "#" + target.getId())
                    + " porque está en estado " + targetStatus);
        }

        int addedLines = 0;
        for (ExchangeLine line : exchangeLines) {
            if (line.noShipmentLine()) {
                continue; // el producto que se envía ya va en este envío
            }
            itemRepository.save(buildExchangeShipmentItem(target.getId(), line));
            addedLines++;
        }

        String rel = original.getShipmentNumber() != null
                ? ("ENVIO_REL=" + original.getShipmentNumber())
                : ("VENTA_REL=" + original.getId());
        String extra = (req.getObservations() != null && !req.getObservations().isBlank())
                ? " " + req.getObservations().trim()
                : "";
        // Sin líneas agregadas el envío sigue siendo una venta normal: no se marca como cambio Q0
        // (esa marca hace que el despacho consuma Devoluciones primero).
        String tag = addedLines > 0
                ? EXCHANGE_TAG_PREFIX + rel + ")" + extra
                : "CAMBIO relacionado con " + (original.getShipmentNumber() != null
                        ? original.getShipmentNumber() : ("venta " + original.getId()))
                        + " (el producto ya iba en este envío)" + extra;
        String currentObs = target.getObservations();
        target.setObservations((currentObs == null || currentObs.isBlank()) ? tag : currentObs + " | " + tag);

        if (req.getGuideNumber() != null && !req.getGuideNumber().isBlank()) {
            target.setGuideNumber(req.getGuideNumber().trim());
        }
        if ((target.getShippingCarrier() == null || target.getShippingCarrier().isBlank())
                && req.getShippingCarrier() != null && !req.getShippingCarrier().isBlank()) {
            target.setShippingCarrier(req.getShippingCarrier().trim());
        }

        onlineSaleShipmentNumberService.assignIfMissing(target);
        target.setSkipAmountCalculation(true);
        target.setUpdatedBy(securityUtil.getCurrentUserId());
        saleRepository.save(target);
        return target;
    }

    /** Envíos (ventas con ENVL) para elegir como destino de un CAMBIO. */
    @Transactional(readOnly = true)
    public List<OnlineSaleResponse> searchShipments(String query) {
        String q = query != null ? query.trim() : "";
        return saleRepository.searchShipments(q, org.springframework.data.domain.PageRequest.of(0, 30)).stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    private List<ExchangeLine> resolveExchangeLines(OnlineSaleEntity original, OnlineSaleExchangeRequest req)
            throws BusinessException {
        List<OnlineSaleExchangeRequest.ExchangeItemRequest> requested = req != null && req.getItems() != null
                ? req.getItems()
                : List.of();

        // Lo devuelto se valida contra la venta original; el reemplazo puede ser otro artículo, así que
        // cada combinación devuelto + reemplazo es su propia línea del envío Q0.
        Map<String, Integer> requestedQty = new LinkedHashMap<>();
        Map<String, RequestedExchange> requestedLines = new LinkedHashMap<>();
        for (OnlineSaleExchangeRequest.ExchangeItemRequest item : requested) {
            if (item == null || item.getProductId() == null) {
                continue;
            }
            int qty = item.getQuantity() != null ? item.getQuantity() : 1;
            if (qty <= 0) {
                continue;
            }
            String returnedKey = exchangeLineKey(item.getProductId(), item.getColorId(), item.getSize());
            requestedQty.merge(returnedKey, qty, Integer::sum);

            Long replacementProductId = item.getReplacementProductId();
            Long replacementColorId = null;
            String replacementSize = null;
            if (replacementProductId != null) {
                if (!productRepository.existsById(replacementProductId)) {
                    throw new BusinessException("El artículo de reemplazo del cambio no existe.");
                }
                replacementColorId = item.getReplacementColorId();
                replacementSize = item.getReplacementSize() != null ? item.getReplacementSize().trim() : "";
                if (exchangeLineKey(replacementProductId, replacementColorId, replacementSize).equals(returnedKey)) {
                    // Eligió el mismo artículo en el selector: es un cambio normal.
                    replacementProductId = null;
                    replacementColorId = null;
                    replacementSize = null;
                }
            }
            boolean noShipmentLine = Boolean.TRUE.equals(item.getNoShipmentLine());
            if (noShipmentLine) {
                if (req.getTargetOnlineSaleId() == null) {
                    throw new BusinessException(
                            "«Ya va en el envío» solo se puede usar al agregar el cambio a un envío existente.");
                }
                if (item.getReplacementProductId() == null) {
                    throw new BusinessException(
                            "Indique qué producto se envió (el que ya va en el envío existente).");
                }
            }
            String sentKey = replacementProductId == null
                    ? "SAME"
                    : exchangeLineKey(replacementProductId, replacementColorId, replacementSize);
            String lineKey = returnedKey + "=>" + (noShipmentLine ? "NOLINE:" : "") + sentKey;
            RequestedExchange prev = requestedLines.get(lineKey);
            requestedLines.put(lineKey, new RequestedExchange(
                    returnedKey,
                    (prev != null ? prev.quantity() : 0) + qty,
                    replacementProductId,
                    replacementColorId,
                    replacementSize,
                    noShipmentLine));
        }
        if (requestedQty.isEmpty()) {
            throw new BusinessException("Debe especificar al menos un item para el CAMBIO");
        }

        Map<String, OnlineSaleItemEntity> soldByKey = new LinkedHashMap<>();
        Map<String, Integer> soldQty = new HashMap<>();
        for (OnlineSaleItemEntity sold : resolveOriginalSaleLines(original)) {
            if (sold.getProductId() == null) {
                continue;
            }
            String key = exchangeLineKey(sold.getProductId(), sold.getColorId(), sold.getSize());
            soldByKey.putIfAbsent(key, sold);
            soldQty.merge(key, lineQuantity(sold.getQuantity()), Integer::sum);
        }

        Map<String, Integer> alreadyReturned = returnedQuantityByLine(original.getId());
        for (Map.Entry<String, Integer> entry : requestedQty.entrySet()) {
            OnlineSaleItemEntity source = soldByKey.get(entry.getKey());
            if (source == null) {
                throw new BusinessException("El producto del cambio no pertenece a la venta original.");
            }
            int remaining = soldQty.getOrDefault(entry.getKey(), 0) - alreadyReturned.getOrDefault(entry.getKey(), 0);
            if (entry.getValue() > remaining) {
                String label = source.getProductCode() != null ? source.getProductCode() : ("producto " + source.getProductId());
                throw new BusinessException(
                        "La cantidad del cambio de " + label + " supera lo disponible. Disponible: " + Math.max(remaining, 0));
            }
        }

        List<ExchangeLine> lines = new ArrayList<>();
        for (RequestedExchange req1 : requestedLines.values()) {
            lines.add(new ExchangeLine(
                    soldByKey.get(req1.returnedKey()),
                    req1.quantity(),
                    req1.replacementProductId(),
                    req1.replacementColorId(),
                    req1.replacementSize(),
                    req1.noShipmentLine()));
        }
        return lines;
    }

    private record RequestedExchange(
            String returnedKey,
            int quantity,
            Long replacementProductId,
            Long replacementColorId,
            String replacementSize,
            boolean noShipmentLine) {}

    private List<OnlineSaleItemEntity> resolveOriginalSaleLines(OnlineSaleEntity sale) {
        List<OnlineSaleItemEntity> items = itemRepository.findByOnlineSaleIdOrderByIdAsc(sale.getId());
        if (items != null && !items.isEmpty()) {
            return items;
        }
        if (sale.getProductId() == null) {
            return List.of();
        }
        return List.of(OnlineSaleItemEntity.builder()
                .productId(sale.getProductId())
                .productCode(sale.getProductCode())
                .productName(sale.getProductName())
                .colorId(sale.getColorId())
                .colorName(sale.getColorName())
                .size(sale.getSize())
                .quantity(sale.getQuantity() != null ? sale.getQuantity() : 1)
                .unitPrice(sale.getUnitPrice())
                .build());
    }

    /** Por producto: lo que el cliente ya devolvió o tiene pendiente de entregar por un cambio. */
    private Map<String, Integer> returnedQuantityByLine(Long onlineSaleId) {
        Map<String, Integer> returned = new HashMap<>();
        Map<Long, OnlineSaleReturnEntity> headers = onlineSaleReturnRepository
                .findByOnlineSaleIdInOrderByIdAsc(List.of(onlineSaleId)).stream()
                .collect(Collectors.toMap(OnlineSaleReturnEntity::getId, h -> h));
        for (OnlineSaleReturnLineEntity line : onlineSaleReturnLineRepository.findByOnlineSaleId(onlineSaleId)) {
            if (line.getProductId() == null) {
                continue;
            }
            returned.merge(
                    exchangeLineKey(line.getProductId(), line.getColorId(), line.getSize()),
                    OnlineSaleReturnReceptionService.committedUnits(headers.get(line.getReturnId()), line),
                    Integer::sum);
        }
        return returned;
    }

    /**
     * Documento del cambio: qué devuelve el cliente y qué se le envía. No mueve inventario, salvo que quien
     * registra indique que el producto ya está en bodega.
     */
    private void registerExchangeReturn(
            OnlineSaleEntity original,
            List<ExchangeLine> lines,
            OnlineSaleExchangeRequest req,
            String exchangeShipmentNumber) throws ResourceNotFoundException, BusinessException {
        OnlineSaleReturnEntity header = onlineSaleReturnRepository.save(OnlineSaleReturnEntity.builder()
                .onlineSaleId(original.getId())
                .relatedShipmentNumber(original.getShipmentNumber())
                .exchangeShipmentNumber(exchangeShipmentNumber)
                .returnReason(truncate(exchangeReason(req), 500))
                .itemCondition(OnlineSaleReturnEntity.CONDITION_UNCHECKED)
                .receptionStatus(OnlineSaleReturnEntity.RECEPTION_PENDING)
                .createdBy(securityUtil.getCurrentUserId())
                .build());

        for (ExchangeLine line : lines) {
            OnlineSaleItemEntity source = line.source();
            // Lo que salió a cambio (mismo artículo, otro, o el que ya iba en el envío destino)
            OnlineSaleItemEntity sent = buildExchangeShipmentItem(null, line);
            onlineSaleReturnLineRepository.save(OnlineSaleReturnLineEntity.builder()
                    .returnId(header.getId())
                    .productId(source.getProductId())
                    .productCode(source.getProductCode())
                    .productName(source.getProductName())
                    .colorId(source.getColorId())
                    .colorName(source.getColorName())
                    .size(source.getSize())
                    .quantity(line.quantity())
                    .unitPrice(source.getUnitPrice())
                    .sentProductId(sent.getProductId())
                    .sentProductCode(sent.getProductCode())
                    .sentProductName(sent.getProductName())
                    .sentColorId(sent.getColorId())
                    .sentColorName(sent.getColorName())
                    .sentSize(sent.getSize())
                    .receivedQuantity(0)
                    .receivedDamagedQuantity(0)
                    .build());
        }

        boolean alreadyInWarehouse = req != null && Boolean.TRUE.equals(req.getProductReceived());
        if (alreadyInWarehouse) {
            returnReceptionService.receiveAll(header.getId(), req.getReceivedCondition());
        }
        noteOriginalSaleExchange(original, exchangeShipmentNumber, alreadyInWarehouse);
    }

    /** Marca que deja `createExchange` en las observaciones de la venta de reemplazo. */
    public static final String EXCHANGE_TAG_PREFIX = "CAMBIO_Q0(";

    /**
     * True si la venta es un cambio (envío Q0 de reemplazo): su despacho consume Devoluciones primero. Lo que
     * devuelve el cliente no cuenta ahí hasta que bodega lo recibe.
     */
    public static boolean isExchangeSale(OnlineSaleEntity sale) {
        return sale != null && sale.getObservations() != null
                && sale.getObservations().contains(EXCHANGE_TAG_PREFIX);
    }

    private void noteOriginalSaleExchange(
            OnlineSaleEntity original, String exchangeShipmentNumber, boolean alreadyInWarehouse) {
        String note = (alreadyInWarehouse ? "CAMBIO: producto recibido en bodega" : "CAMBIO: producto por recibir")
                + (exchangeShipmentNumber != null && !exchangeShipmentNumber.isBlank()
                ? " · envío " + exchangeShipmentNumber.trim()
                : "");
        String current = original.getObservations() != null ? original.getObservations().trim() : "";
        original.setObservations(truncate(current.isBlank() ? note : current + " | " + note, 2000));
        original.setUpdatedBy(securityUtil.getCurrentUserId());
        saleRepository.save(original);
    }

    private String exchangeReason(OnlineSaleExchangeRequest req) {
        String observations = req != null && req.getObservations() != null ? req.getObservations().trim() : "";
        if (observations.isBlank()) {
            return "CAMBIO";
        }
        return observations.toUpperCase(Locale.ROOT).startsWith("CAMBIO")
                ? observations
                : "CAMBIO: " + observations;
    }

    private static String exchangeLineKey(Long productId, Long colorId, String size) {
        String sizeNorm = size == null ? "" : size.trim().toUpperCase(Locale.ROOT);
        return productId + ":" + (colorId == null ? "null" : colorId) + ":" + sizeNorm;
    }

    private static int lineQuantity(Integer quantity) {
        if (quantity == null) {
            return 1;
        }
        return Math.max(quantity, 0);
    }

    private static String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }

    /**
     * {@code source} es lo que el cliente devuelve (entra a Devoluciones al recibirlo). Si {@code replacementProductId}
     * es null se reenvía el mismo artículo; si no, sale ese otro artículo (con su color y talla).
     * Con {@code noShipmentLine} lo que se envía ya va en el envío destino: solo se registra la devolución.
     */
    private record ExchangeLine(
            OnlineSaleItemEntity source,
            int quantity,
            Long replacementProductId,
            Long replacementColorId,
            String replacementSize,
            boolean noShipmentLine) {

        ExchangeLine(OnlineSaleItemEntity source, int quantity) {
            this(source, quantity, null, null, null, false);
        }

        boolean isReplacedByOtherArticle() {
            return replacementProductId != null;
        }
    }

    /** Línea del envío Q0 (precio 0): el mismo artículo devuelto o el de reemplazo elegido. */
    private OnlineSaleItemEntity buildExchangeShipmentItem(Long onlineSaleId, ExchangeLine line) {
        OnlineSaleItemEntity source = line.source();
        boolean other = line.isReplacedByOtherArticle();
        OnlineSaleItemEntity item = OnlineSaleItemEntity.builder()
                .onlineSaleId(onlineSaleId)
                .productId(other ? line.replacementProductId() : source.getProductId())
                .colorId(other ? line.replacementColorId() : source.getColorId())
                .size(other ? line.replacementSize() : source.getSize())
                .quantity(line.quantity())
                .unitPrice(BigDecimal.ZERO)
                .build();
        enrichItemWithProductAndColor(item);
        return item;
    }

    private void enrichItemWithProductAndColor(OnlineSaleItemEntity item) {
        if (item.getProductId() != null) {
            ProductEntity product = productRepository.findById(item.getProductId()).orElse(null);
            if (product != null) {
                item.setProductCode(product.getCode());
                item.setProductName(product.getName());
            }
        }
        if (item.getColorId() != null) {
            ColorEntity color = colorRepository.findById(item.getColorId()).orElse(null);
            if (color != null) {
                item.setColorName(color.getName());
            }
        }
    }

    /**
     * Obtener inventario de devoluciones por rango de fechas.
     */
    @Transactional(readOnly = true)
    public List<ReturnInventoryEntity> getReturnInventory(LocalDate startDate, LocalDate endDate) {
        if (startDate != null && endDate != null) {
            return returnInventoryRepository.findByReturnDateBetweenOrderByReturnDateDesc(startDate, endDate);
        }
        return returnInventoryRepository.findAllByOrderByReturnDateDesc();
    }

    @Transactional(readOnly = true)
    public List<OnlineSaleReturnEntity> getReturnEvents(LocalDate startDate, LocalDate endDate) {
        if (startDate != null && endDate != null) {
            LocalDateTime start = startDate.atStartOfDay();
            LocalDateTime end = endDate.plusDays(1).atStartOfDay().minusNanos(1);
            return onlineSaleReturnRepository.findByCreatedAtBetweenOrderByIdDesc(start, end);
        }
        return onlineSaleReturnRepository.findAllByOrderByIdDesc();
    }

    @Transactional(readOnly = true)
    public OnlineSaleReturnPrintResponse getReturnForPrint(Long returnId) throws ResourceNotFoundException {
        OnlineSaleReturnEntity header = onlineSaleReturnRepository.findById(returnId)
                .orElseThrow(() -> new ResourceNotFoundException("Return", returnId));
        OnlineSaleEntity sale = saleRepository.findById(header.getOnlineSaleId())
                .orElseThrow(() -> new ResourceNotFoundException("Online Sale", header.getOnlineSaleId()));

        List<OnlineSaleReturnLineEntity> lines = onlineSaleReturnLineRepository.findByReturnIdOrderByIdAsc(returnId);
        if (lines == null) lines = List.of();
        List<OnlineSaleReturnPrintResponse.ReturnLine> items = lines.stream()
                .map(l -> OnlineSaleReturnPrintResponse.ReturnLine.builder()
                        .productId(l.getProductId())
                        .productCode(l.getProductCode())
                        .productName(l.getProductName())
                        .colorId(l.getColorId())
                        .colorName(l.getColorName())
                        .size(l.getSize())
                        .quantity(l.getQuantity())
                        .unitPrice(l.getUnitPrice())
                        .subtotal(l.getSubtotal())
                        .build())
                .toList();

        BigDecimal total = items.stream()
                .map(it -> it.getSubtotal() != null ? it.getSubtotal() : BigDecimal.ZERO)
                .reduce(BigDecimal.ZERO, BigDecimal::add);

        LocalDate returnDate = header.getCreatedAt() != null ? header.getCreatedAt().toLocalDate() : GuatemalaDateTime.today();
        List<OnlineSaleReturnPrintResponse.ReturnLine> sentItems = lines.stream()
                .filter(l -> l.getSentProductId() != null)
                .map(l -> OnlineSaleReturnPrintResponse.ReturnLine.builder()
                        .productId(l.getSentProductId())
                        .productCode(l.getSentProductCode())
                        .productName(l.getSentProductName())
                        .colorId(l.getSentColorId())
                        .colorName(l.getSentColorName())
                        .size(l.getSentSize())
                        .quantity(l.getQuantity())
                        .build())
                .toList();

        return OnlineSaleReturnPrintResponse.builder()
                .returnId(header.getId())
                .onlineSaleId(sale.getId())
                .saleNumber(sale.getSaleNumber())
                .relatedShipmentNumber(header.getRelatedShipmentNumber())
                .exchangeShipmentNumber(header.getExchangeShipmentNumber())
                .customerName(sale.getCustomerName())
                .address(sale.getAddress())
                .phone(sale.getPhone())
                .phone2(sale.getPhone2())
                .returnReason(header.getReturnReason())
                .itemCondition(header.getItemCondition())
                .receptionStatus(header.getReceptionStatus())
                .returnDate(returnDate)
                .totalAmount(total)
                .items(items)
                .sentItems(sentItems)
                .build();
    }

    /**
     * Resumen legible por documento para el listado de cambios/devoluciones:
     * {@code returned} = lo que regresó, {@code sent} = lo que se envió a cambio (vacío si no se registró).
     */
    @Transactional(readOnly = true)
    public Map<Long, Map<String, String>> summarizeReturnEventLines(List<OnlineSaleReturnEntity> events) {
        List<Long> ids = events.stream().map(OnlineSaleReturnEntity::getId).toList();
        Map<Long, Map<String, String>> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        Map<Long, List<OnlineSaleReturnLineEntity>> byReturn = onlineSaleReturnLineRepository
                .findByReturnIdInOrderByIdAsc(ids).stream()
                .collect(Collectors.groupingBy(OnlineSaleReturnLineEntity::getReturnId, LinkedHashMap::new, Collectors.toList()));
        for (Long id : ids) {
            List<OnlineSaleReturnLineEntity> lines = byReturn.getOrDefault(id, List.of());
            Map<String, String> row = new LinkedHashMap<>();
            row.put("returned", lines.stream()
                    .map(l -> describeArticle(l.getProductCode(), l.getProductName(), l.getColorName(), l.getSize(), l.getQuantity()))
                    .collect(Collectors.joining("\n")));
            row.put("sent", lines.stream()
                    .filter(l -> l.getSentProductId() != null)
                    .map(l -> describeArticle(l.getSentProductCode(), l.getSentProductName(), l.getSentColorName(), l.getSentSize(), l.getQuantity()))
                    .collect(Collectors.joining("\n")));
            out.put(id, row);
        }
        return out;
    }

    private static String describeArticle(String code, String name, String color, String size, Integer qty) {
        String variant = java.util.stream.Stream.of(color, size)
                .filter(v -> v != null && !v.isBlank())
                .collect(Collectors.joining(" / "));
        return (code != null ? code + " " : "") + (name != null ? name : "")
                + (variant.isBlank() ? "" : " · " + variant)
                + " x" + (qty != null ? qty : 1);
    }

    // ─── Vincular a OP ──────────────────────────────────────────────

    public void linkToProductionOrder(List<Long> saleIds, Long productionOrderId) {
        List<OnlineSaleEntity> sales = saleRepository.findAllById(saleIds);
        for (OnlineSaleEntity sale : sales) {
            sale.setInProductionOrder(true);
            sale.setProductionOrderId(productionOrderId);
            sale.setStatus("EN_PRODUCCION");
        }
        saleRepository.saveAll(sales);
    }

    // ─── Helpers ────────────────────────────────────────────────────

    /**
     * Recalcula netAmount y totalAmount desde online_sale_item.
     * Corrige ventas donde se agregaron líneas sin actualizar el encabezado (p. ej. merge #-OP).
     */
    void recalculateAmountsFromItems(OnlineSaleEntity entity) {
        if (entity == null || entity.getId() == null) {
            return;
        }
        List<OnlineSaleItemEntity> items = itemRepository.findByOnlineSaleIdOrderByIdAsc(entity.getId());
        if (items == null || items.isEmpty()) {
            return;
        }
        BigDecimal net = BigDecimal.ZERO;
        for (OnlineSaleItemEntity item : items) {
            net = net.add(resolveItemLineTotal(item));
        }
        entity.setNetAmount(net);
        BigDecimal shipping = entity.getShippingCost() != null ? entity.getShippingCost() : BigDecimal.ZERO;
        entity.setTotalAmount(net.add(shipping));
        entity.setSkipAmountCalculation(true);
    }

    private static BigDecimal resolveItemLineTotal(OnlineSaleItemEntity item) {
        if (item.getSubtotal() != null) {
            return item.getSubtotal();
        }
        if (item.getUnitPrice() != null && item.getQuantity() != null) {
            return item.getUnitPrice().multiply(BigDecimal.valueOf(item.getQuantity()));
        }
        return BigDecimal.ZERO;
    }

    private void saveItems(Long saleId, List<OnlineSaleRequest.SaleItemRequest> itemReqs) {
        for (OnlineSaleRequest.SaleItemRequest ir : itemReqs) {
            OnlineSaleItemEntity item = OnlineSaleItemEntity.builder()
                    .onlineSaleId(saleId)
                    .productId(ir.getProductId())
                    .colorId(ir.getColorId())
                    .size(ir.getSize())
                    .quantity(ir.getQuantity() != null ? ir.getQuantity() : 1)
                    .unitPrice(ir.getUnitPrice() != null ? ir.getUnitPrice() : BigDecimal.ZERO)
                    .build();

            // Resolver producto
            if (ir.getProductId() != null) {
                ProductEntity product = productRepository.findById(ir.getProductId()).orElse(null);
                if (product != null) {
                    item.setProductCode(product.getCode());
                    item.setProductName(product.getName());
                    if (ir.getUnitPrice() == null && product.getSalePrice() != null) {
                        item.setUnitPrice(product.getSalePrice());
                    }
                }
            }
            // Resolver color
            if (ir.getColorId() != null) {
                ColorEntity color = colorRepository.findById(ir.getColorId()).orElse(null);
                if (color != null) {
                    item.setColorName(color.getName());
                }
            }

            itemRepository.save(item);
        }
    }

    private void saveSingleItemFromLegacy(OnlineSaleEntity sale) {
        OnlineSaleItemEntity item = OnlineSaleItemEntity.builder()
                .onlineSaleId(sale.getId())
                .productId(sale.getProductId())
                .productCode(sale.getProductCode())
                .productName(sale.getProductName())
                .colorId(sale.getColorId())
                .colorName(sale.getColorName())
                .size(sale.getSize())
                .quantity(sale.getQuantity() != null ? sale.getQuantity() : 1)
                .unitPrice(sale.getUnitPrice() != null ? sale.getUnitPrice() : BigDecimal.ZERO)
                .build();
        itemRepository.save(item);
    }

    private void copyFirstItemToLegacy(OnlineSaleEntity entity, OnlineSaleRequest.SaleItemRequest first) {
        // Copiar primer producto a campos legacy para compatibilidad
        entity.setProductId(first.getProductId());
        entity.setColorId(first.getColorId());
        entity.setSize(first.getSize());
        entity.setQuantity(first.getQuantity() != null ? first.getQuantity() : 1);
        entity.setUnitPrice(first.getUnitPrice());
        enrichWithProductAndColor(entity, first.getProductId(), first.getColorId(), first.getUnitPrice());
    }

    private void enrichWithProductAndColor(OnlineSaleEntity entity, Long productId, Long colorId, BigDecimal overridePrice) {
        if (productId != null) {
            ProductEntity product = productRepository.findById(productId).orElse(null);
            if (product != null) {
                entity.setProductCode(product.getCode());
                entity.setProductName(product.getName());
                if (overridePrice == null && product.getSalePrice() != null) {
                    entity.setUnitPrice(product.getSalePrice());
                }
            }
        }
        if (colorId != null) {
            ColorEntity color = colorRepository.findById(colorId).orElse(null);
            if (color != null) {
                entity.setColorName(color.getName());
            }
        }
    }

    private OnlineSaleEntity mapToEntity(OnlineSaleEntity entity, OnlineSaleRequest req) {
        if (req.getCustomerName() != null) entity.setCustomerName(req.getCustomerName());
        if (req.getAddress() != null) entity.setAddress(req.getAddress());
        if (req.getPhone() != null) entity.setPhone(req.getPhone());
        if (req.getPhone2() != null) entity.setPhone2(req.getPhone2());
        if (req.getPackaging() != null) entity.setPackaging(req.getPackaging());
        if (req.getPaymentMethod() != null) entity.setPaymentMethod(req.getPaymentMethod());
        if (req.getInvoiceTaxId() != null) entity.setInvoiceTaxId(req.getInvoiceTaxId());
        if (req.getProductId() != null) entity.setProductId(req.getProductId());
        if (req.getColorId() != null) entity.setColorId(req.getColorId());
        if (req.getSize() != null) entity.setSize(req.getSize());
        if (req.getQuantity() != null) entity.setQuantity(req.getQuantity());
        if (req.getUnitPrice() != null) entity.setUnitPrice(req.getUnitPrice());
        // totalAmount NO se setea desde el request; se calcula automáticamente: net + envío
        if (req.getShippingCarrier() != null) entity.setShippingCarrier(req.getShippingCarrier());
        if (req.getSaleDate() != null) entity.setSaleDate(req.getSaleDate());
        else if (entity.getSaleDate() == null) entity.setSaleDate(GuatemalaDateTime.today());
        if (req.getSocialNetwork() != null) entity.setSocialNetwork(req.getSocialNetwork());
        if (req.getEmail() != null) entity.setEmail(req.getEmail());
        if (req.getGuideNumber() != null) entity.setGuideNumber(req.getGuideNumber());
        if (req.getPaymentAuthorization() != null) entity.setPaymentAuthorization(req.getPaymentAuthorization());
        // El estado de la venta se controla por flujo del sistema (producción/distribución/QA),
        // no por edición manual desde formularios genéricos.
        if (req.getObservations() != null) entity.setObservations(req.getObservations());
        if (req.getSalesperson() != null) entity.setSalesperson(req.getSalesperson());
        if (req.getPromotionName() != null) {
            String promo = req.getPromotionName().trim();
            entity.setPromotionName(promo.isEmpty() ? null : (promo.length() > 150 ? promo.substring(0, 150) : promo));
            entity.setPromotionDiscount(promo.isEmpty() || req.getPromotionDiscount() == null
                    ? null
                    : req.getPromotionDiscount().max(java.math.BigDecimal.ZERO).setScale(2, java.math.RoundingMode.HALF_UP));
        }
        return entity;
    }

    private static final int RESPONSE_BATCH_SIZE = 1000;

    private OnlineSaleResponse toResponse(OnlineSaleEntity e) {
        List<OnlineSaleItemEntity> items = itemRepository.findByOnlineSaleIdOrderByIdAsc(e.getId());
        Optional<TaxInvoiceEntity> invoice = e.getInvoiceId() != null
                ? taxInvoiceRepository.findById(e.getInvoiceId())
                : taxInvoiceRepository.findBySourceTypeAndSourceId("ONLINE_SALE", e.getId());
        return toResponse(e, items, invoice);
    }

    /**
     * Listados: carga los items y las facturas de todas las ventas en consultas por lote en vez de dos consultas
     * por cada venta (con un rango de fechas grande eran cientos de consultas).
     */
    private List<OnlineSaleResponse> toResponses(List<OnlineSaleEntity> sales) {
        if (sales == null || sales.isEmpty()) {
            return new ArrayList<>();
        }
        List<Long> saleIds = sales.stream().map(OnlineSaleEntity::getId).collect(Collectors.toList());
        Map<Long, List<OnlineSaleItemEntity>> itemsBySale = new HashMap<>();
        for (List<Long> batch : partition(saleIds)) {
            for (OnlineSaleItemEntity item : itemRepository.findByOnlineSaleIdInOrderByIdAsc(batch)) {
                itemsBySale.computeIfAbsent(item.getOnlineSaleId(), k -> new ArrayList<>()).add(item);
            }
        }

        List<Long> invoiceIds = sales.stream()
                .map(OnlineSaleEntity::getInvoiceId).filter(Objects::nonNull).distinct().collect(Collectors.toList());
        Map<Long, TaxInvoiceEntity> invoiceById = new HashMap<>();
        for (List<Long> batch : partition(invoiceIds)) {
            for (TaxInvoiceEntity invoice : taxInvoiceRepository.findAllById(batch)) {
                invoiceById.put(invoice.getId(), invoice);
            }
        }
        List<Long> saleIdsWithoutInvoiceId = sales.stream()
                .filter(s -> s.getInvoiceId() == null)
                .map(OnlineSaleEntity::getId).collect(Collectors.toList());
        Map<Long, TaxInvoiceEntity> invoiceBySaleId = new HashMap<>();
        for (List<Long> batch : partition(saleIdsWithoutInvoiceId)) {
            // Orden por id descendente: si hubiera mas de una, gana la mas reciente (putIfAbsent).
            for (TaxInvoiceEntity invoice
                    : taxInvoiceRepository.findBySourceTypeAndSourceIdInOrderByIdDesc("ONLINE_SALE", batch)) {
                invoiceBySaleId.putIfAbsent(invoice.getSourceId(), invoice);
            }
        }

        List<OnlineSaleResponse> responses = new ArrayList<>(sales.size());
        for (OnlineSaleEntity sale : sales) {
            Optional<TaxInvoiceEntity> invoice = sale.getInvoiceId() != null
                    ? Optional.ofNullable(invoiceById.get(sale.getInvoiceId()))
                    : Optional.ofNullable(invoiceBySaleId.get(sale.getId()));
            responses.add(toResponse(sale, itemsBySale.getOrDefault(sale.getId(), List.of()), invoice));
        }
        return responses;
    }

    private static List<List<Long>> partition(List<Long> ids) {
        List<List<Long>> batches = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += RESPONSE_BATCH_SIZE) {
            batches.add(ids.subList(i, Math.min(ids.size(), i + RESPONSE_BATCH_SIZE)));
        }
        return batches;
    }

    private OnlineSaleResponse toResponse(
            OnlineSaleEntity e, List<OnlineSaleItemEntity> items, Optional<TaxInvoiceEntity> invoiceOpt) {
        List<OnlineSaleResponse.SaleItemResponse> itemResponses;
        if (items != null && !items.isEmpty()) {
            itemResponses = items.stream().map(item -> OnlineSaleResponse.SaleItemResponse.builder()
                    .id(item.getId())
                    .productId(item.getProductId())
                    .productCode(item.getProductCode())
                    .productName(item.getProductName())
                    .colorId(item.getColorId())
                    .colorName(item.getColorName())
                    .size(item.getSize())
                    .quantity(item.getQuantity())
                    .unitPrice(item.getUnitPrice())
                    .subtotal(item.getSubtotal())
                    .build()
            ).collect(Collectors.toList());
        } else {
            // Fallback: crear item desde campos legacy
            itemResponses = new ArrayList<>();
            if (e.getProductId() != null) {
                BigDecimal sub = (e.getUnitPrice() != null && e.getQuantity() != null)
                        ? e.getUnitPrice().multiply(BigDecimal.valueOf(e.getQuantity()))
                        : e.getTotalAmount();
                itemResponses.add(OnlineSaleResponse.SaleItemResponse.builder()
                        .productId(e.getProductId())
                        .productCode(e.getProductCode())
                        .productName(e.getProductName())
                        .colorId(e.getColorId())
                        .colorName(e.getColorName())
                        .size(e.getSize())
                        .quantity(e.getQuantity())
                        .unitPrice(e.getUnitPrice())
                        .subtotal(sub)
                        .build());
            }
        }

        OnlineSaleResponse.OnlineSaleResponseBuilder builder = OnlineSaleResponse.builder()
                .id(e.getId())
                .saleNumber(e.getSaleNumber())
                .customerName(e.getCustomerName())
                .address(e.getAddress())
                .phone(e.getPhone())
                .phone2(e.getPhone2())
                .packaging(e.getPackaging())
                .paymentMethod(e.getPaymentMethod())
                .paymentMethodDisplay(PAYMENT_METHOD_DISPLAY.getOrDefault(e.getPaymentMethod(), e.getPaymentMethod()))
                .invoiceTaxId(e.getInvoiceTaxId())
                .productId(e.getProductId())
                .productCode(e.getProductCode())
                .productName(e.getProductName())
                .colorId(e.getColorId())
                .colorName(e.getColorName())
                .size(e.getSize())
                .quantity(e.getQuantity())
                .unitPrice(e.getUnitPrice())
                .totalAmount(e.getTotalAmount())
                .shippingCost(e.getShippingCost())
                .netAmount(e.getNetAmount())
                .shippingCarrier(e.getShippingCarrier())
                .saleDate(e.getSaleDate())
                .socialNetwork(e.getSocialNetwork())
                .email(e.getEmail())
                .shipmentNumber(e.getShipmentNumber())
                .guideNumber(e.getGuideNumber())
                .paymentAuthorization(e.getPaymentAuthorization())
                .status(e.getStatus())
                .observations(e.getObservations())
                .salesperson(e.getSalesperson())
                .promotionName(e.getPromotionName())
                .promotionDiscount(e.getPromotionDiscount())
                .inProductionOrder(e.getInProductionOrder())
                .productionOrderId(e.getProductionOrderId())
                .createdAt(e.getCreatedAt())
                .createdBy(e.getCreatedBy())
                .items(itemResponses);
        applyInvoiceFields(builder, invoiceOpt);
        return builder.build();
    }

    private void applyInvoiceFields(
            OnlineSaleResponse.OnlineSaleResponseBuilder builder, Optional<TaxInvoiceEntity> invoiceOpt) {
        invoiceOpt.ifPresent(invoice -> builder
                .invoiceId(invoice.getId())
                .invoiceStatus(invoice.getStatus())
                .invoiceFelUuid(invoice.getFelUuid())
                .invoiceFelSerie(invoice.getFelSerie())
                .invoiceFelNumero(invoice.getFelNumero())
                .invoiceFelError(invoice.getFelError())
                .invoiceFelCertifiedAt(invoice.getFelCertifiedAt()));
    }
}
