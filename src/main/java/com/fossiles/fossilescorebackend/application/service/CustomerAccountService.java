package com.fossiles.fossilescorebackend.application.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.dto.request.CustomerAccountDocumentSettlementRequest;
import com.fossiles.fossilescorebackend.application.dto.request.CustomerAccountEntryRequest;
import com.fossiles.fossilescorebackend.application.dto.request.CustomerAccountEntryVoidRequest;
import com.fossiles.fossilescorebackend.application.dto.response.*;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.util.CinchoSizePricing;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.*;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.*;
import com.fossiles.fossilescorebackend.infrastructure.util.DeliveryRouteCatalog;
import com.fossiles.fossilescorebackend.infrastructure.util.ProductInventorySizesJson;
import com.fossiles.fossilescorebackend.infrastructure.util.ProductionOrderItemPricing;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class CustomerAccountService {

    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_VOID = "VOID";
    private static final String TYPE_CHARGE = "CHARGE";
    private static final String TYPE_PAYMENT = "PAYMENT";
    private static final String TYPE_CREDIT_NOTE = "CREDIT_NOTE";
    private static final String TYPE_OPENING_BALANCE = "OPENING_BALANCE";
    private static final String TYPE_RETURN = "RETURN";
    private static final String TYPE_CHARGE_ADJUSTMENT = "CHARGE_ADJUSTMENT";
    /**
     * true: el cargo vence el día del primer envío + días de crédito (sin fecha hasta ese envío).
     * false: el cargo vence en la fecha del cargo + días de crédito.
     */
    static final boolean CHARGE_DUE_FROM_FIRST_SHIPMENT = true;
    /**
     * Marca en {@code product_shipment.notes} de un envío histórico: lo crea el script
     * backfill-historical-shipments-for-receivables.sql para una orden anterior a "Preparar envíos" (solo tenía su
     * ENVP). Se crea en CONFIRMED y no trae líneas de producto: al pasarlo a SENT cuenta como que salió toda la orden.
     */
    public static final String HISTORICAL_SHIPMENT_NOTE = "ENVIO HISTORICO";
    private static final String CONCEPT_DISCHARGE = "11";
    private static final String CONCEPT_CREDIT_NOTE = "2";
    private static final String OPV_PACKING_TAG = "__OPV_PACKING__:";
    private static final String OPV_SHIPPING_TAG = "__OPV_SHIPPING__:";

    private final CustomerAccountEntryRepository entryRepository;
    private final CustomerRepository customerRepository;
    private final ProductionOrderRepository productionOrderRepository;
    private final ProductionOrderItemRepository productionOrderItemRepository;
    private final ProductionOrderPartialReleaseRepository partialReleaseRepository;
    private final ProductionOrderPartialReleaseLineRepository partialReleaseLineRepository;
    private final ProductShipmentRepository productShipmentRepository;
    private final ProductShipmentDetailRepository shipmentDetailRepository;
    private final ProductRepository productRepository;
    private final UserRepository userRepository;
    private final SecurityUtil securityUtil;
    private final ObjectMapper objectMapper;

    @Transactional(readOnly = true)
    public List<CustomerAccountSummaryResponse> getSummary(
            String search,
            boolean luisFelipeOnly,
            boolean positiveBalanceOnly,
            String regionCode,
            Integer routeNumber,
            String routeLocationCode) {
        Set<Long> lfCustomerIds = new HashSet<>(entryRepository.findLuisFelipeReceivableCustomerIds());
        lfCustomerIds.addAll(entryRepository.findCustomerIdsWithLfOrderKindEntries());
        List<CustomerEntity> customers = customerRepository.findAll();

        String searchNorm = search != null ? search.trim().toLowerCase(Locale.ROOT) : "";
        Set<Long> extendedSearchCustomerIds = findExtendedSearchCustomerIds(searchNorm);
        String regionFilter = regionCode != null && !regionCode.isBlank()
                ? regionCode.trim().toUpperCase(Locale.ROOT)
                : null;
        String routeCodeFilter = routeLocationCode != null && !routeLocationCode.isBlank()
                ? routeLocationCode.trim().toUpperCase(Locale.ROOT)
                : null;

        Map<Long, List<CustomerAccountEntryEntity>> entriesByCustomer = visibleEntries(entryRepository.findAll().stream()
                .filter(e -> STATUS_ACTIVE.equalsIgnoreCase(e.getStatus()))
                .toList()).stream()
                .collect(Collectors.groupingBy(CustomerAccountEntryEntity::getCustomerId));

        Map<Long, Long> lfOrderCountByCustomer = productionOrderRepository.findAll().stream()
                .filter(this::isLfReceivableOrder)
                .filter(o -> o.getCustomerId() != null)
                .collect(Collectors.groupingBy(ProductionOrderEntity::getCustomerId, Collectors.counting()));

        List<CustomerAccountSummaryResponse> rows = new ArrayList<>();

        for (CustomerEntity customer : customers) {
            if (luisFelipeOnly && !lfCustomerIds.contains(customer.getId())) {
                continue;
            }
            if (!searchNorm.isEmpty()
                    && !matchesSearch(customer, searchNorm)
                    && !extendedSearchCustomerIds.contains(customer.getId())) {
                continue;
            }

            RouteMeta routeMeta = resolveRouteMeta(customer.getRouteLocationCode());
            if (regionFilter != null) {
                if (routeMeta.regionCode() == null || !regionFilter.equals(routeMeta.regionCode())) {
                    continue;
                }
            }
            if (routeNumber != null) {
                if (routeMeta.routeNumber() == null || !routeNumber.equals(routeMeta.routeNumber())) {
                    continue;
                }
            }
            if (routeCodeFilter != null) {
                String customerCode = customer.getRouteLocationCode() != null
                        ? customer.getRouteLocationCode().trim().toUpperCase(Locale.ROOT)
                        : null;
                if (!routeCodeFilter.equals(customerCode)) {
                    continue;
                }
            }

            List<CustomerAccountEntryEntity> entries = entriesByCustomer.getOrDefault(customer.getId(), List.of());
            BigDecimal balance = computeBalance(entries);
            if (positiveBalanceOnly && balance.compareTo(BigDecimal.ZERO) <= 0 && entries.isEmpty()) {
                continue;
            }
            if (positiveBalanceOnly && balance.compareTo(BigDecimal.ZERO) <= 0 && !lfCustomerIds.contains(customer.getId())) {
                continue;
            }

            LocalDate lastCharge = entries.stream()
                    .filter(e -> isDebitType(e.getEntryType()))
                    .map(CustomerAccountEntryEntity::getEntryDate)
                    .max(LocalDate::compareTo)
                    .orElse(null);
            LocalDate lastPayment = entries.stream()
                    .filter(e -> isCreditType(e.getEntryType()))
                    .map(e -> e.getCollectionDate() != null ? e.getCollectionDate() : e.getEntryDate())
                    .max(LocalDate::compareTo)
                    .orElse(null);

            AccountSplit split = splitBalance(balance);
            KindSplit kindSplit = computeKindSplit(entries);
            rows.add(CustomerAccountSummaryResponse.builder()
                    .customerId(customer.getId())
                    .customerName(customer.getName())
                    .legacyCode(customer.getLegacyCode())
                    .nit(customer.getNit())
                    .phone(customer.getPhone())
                    .balance(balance)
                    .balanceDue(split.due())
                    .creditBalance(split.credit())
                    .balanceDueOpv(kindSplit.opvDue())
                    .balanceDueOpc(kindSplit.opcDue())
                    .lastChargeDate(lastCharge)
                    .lastPaymentDate(lastPayment)
                    .lfOrderCount(lfOrderCountByCustomer.getOrDefault(customer.getId(), 0L).intValue())
                    .routeLocationCode(customer.getRouteLocationCode())
                    .routeRegionCode(routeMeta.regionCode())
                    .routeNumber(routeMeta.routeNumber())
                    .routeLocationLabel(routeMeta.label())
                    .build());
        }

        rows.sort(Comparator
                .comparing((CustomerAccountSummaryResponse r) -> DeliveryRouteCatalog.regionSortOrder(r.getRouteRegionCode()))
                .thenComparing(r -> r.getRouteNumber() == null ? 999 : r.getRouteNumber())
                .thenComparing(r -> r.getRouteLocationCode() == null ? "ZZZZ" : r.getRouteLocationCode())
                .thenComparing(CustomerAccountSummaryResponse::getBalanceDue, Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(r -> Optional.ofNullable(r.getCustomerName()).orElse(""), String.CASE_INSENSITIVE_ORDER));
        return rows;
    }

    @Transactional(readOnly = true)
    public List<CustomerAccountSummaryResponse> getSummary(String search, boolean luisFelipeOnly, boolean positiveBalanceOnly) {
        return getSummary(search, luisFelipeOnly, positiveBalanceOnly, null, null, null);
    }

    @Transactional(readOnly = true)
    public CustomerAccountPrintReportResponse getPrintReport(
            String search,
            boolean luisFelipeOnly,
            boolean positiveBalanceOnly,
            LocalDate from,
            LocalDate to,
            String regionCode,
            Integer routeNumber,
            String routeLocationCode) throws ResourceNotFoundException {
        List<CustomerAccountSummaryResponse> summaries = getSummary(
                search, luisFelipeOnly, positiveBalanceOnly, regionCode, routeNumber, routeLocationCode);
        List<CustomerAccountPrintCustomerSection> sections = new ArrayList<>();
        BigDecimal totalDue = BigDecimal.ZERO;
        BigDecimal totalCredit = BigDecimal.ZERO;

        for (CustomerAccountSummaryResponse summary : summaries) {
            CustomerEntity customer = loadCustomer(summary.getCustomerId());
            CustomerAccountStatementResponse statement = getStatement(summary.getCustomerId(), from, to);
            BigDecimal due = summary.getBalanceDue() != null ? summary.getBalanceDue() : splitBalance(summary.getBalance()).due();
            BigDecimal credit = summary.getCreditBalance() != null
                    ? summary.getCreditBalance()
                    : splitBalance(summary.getBalance()).credit();
            totalDue = totalDue.add(due);
            totalCredit = totalCredit.add(credit);

            sections.add(CustomerAccountPrintCustomerSection.builder()
                    .customerId(summary.getCustomerId())
                    .customerName(summary.getCustomerName())
                    .nit(summary.getNit())
                    .phone(summary.getPhone())
                    .email(customer.getEmail())
                    .address(customer.getAddress())
                    .balance(summary.getBalance())
                    .balanceDue(due)
                    .creditBalance(credit)
                    .lastChargeDate(summary.getLastChargeDate())
                    .lastPaymentDate(summary.getLastPaymentDate())
                    .lfOrderCount(summary.getLfOrderCount())
                    .routeLocationCode(summary.getRouteLocationCode())
                    .routeRegionCode(summary.getRouteRegionCode())
                    .routeNumber(summary.getRouteNumber())
                    .routeLocationLabel(summary.getRouteLocationLabel())
                    .lines(statement.getLines())
                    .build());
        }

        return CustomerAccountPrintReportResponse.builder()
                .generatedAt(LocalDateTime.now())
                .fromDate(from)
                .toDate(to)
                .totalBalanceDue(totalDue.setScale(2, RoundingMode.HALF_UP))
                .totalCreditBalance(totalCredit.setScale(2, RoundingMode.HALF_UP))
                .customerCount(sections.size())
                .customers(sections)
                .build();
    }

    @Transactional(readOnly = true)
    public CustomerAccountBalanceResponse getBalance(Long customerId) throws ResourceNotFoundException {
        loadCustomer(customerId);
        List<CustomerAccountEntryEntity> entries = loadVisibleEntries(customerId);
        BigDecimal balance = computeBalance(entries);
        AccountSplit split = splitBalance(balance);
        KindSplit kindSplit = computeKindSplit(entries);
        return CustomerAccountBalanceResponse.builder()
                .customerId(customerId)
                .balance(balance)
                .balanceDue(split.due())
                .creditBalance(split.credit())
                .balanceDueOpv(kindSplit.opvDue())
                .balanceDueOpc(kindSplit.opcDue())
                .build();
    }

    @Transactional(readOnly = true)
    public CustomerAccountStatementResponse getStatement(Long customerId, LocalDate from, LocalDate to)
            throws ResourceNotFoundException {
        CustomerEntity customer = loadCustomer(customerId);
        List<CustomerAccountEntryEntity> allEntries =
                visibleEntries(entryRepository.findByCustomerIdOrderByEntryDateAscIdAsc(customerId));
        List<CustomerAccountEntryEntity> allActive = allEntries.stream()
                .filter(e -> STATUS_ACTIVE.equalsIgnoreCase(e.getStatus()))
                .toList();

        BigDecimal openingBalance = BigDecimal.ZERO;
        if (from != null) {
            openingBalance = computeBalance(allActive.stream()
                    .filter(e -> e.getEntryDate().isBefore(from))
                    .toList());
        }

        List<CustomerAccountEntryEntity> inRange = allEntries.stream()
                .filter(e -> from == null || !e.getEntryDate().isBefore(from))
                .filter(e -> to == null || !e.getEntryDate().isAfter(to))
                .toList();

        BigDecimal running = openingBalance;
        BigDecimal totalCharges = BigDecimal.ZERO;
        BigDecimal totalPayments = BigDecimal.ZERO;
        BigDecimal totalCreditNotes = BigDecimal.ZERO;
        BigDecimal totalReturns = BigDecimal.ZERO;
        List<CustomerAccountStatementLineResponse> lines = new ArrayList<>();
        Map<Long, ChargeMeta> chargeMetaById = buildChargeMetaMap(allActive);
        Map<Long, LineAllocation> allocationByEntryId = allocateOpenDocuments(customer, allActive);
        Map<Long, String> kindByOrderId = new HashMap<>();

        for (CustomerAccountEntryEntity entry : inRange) {
            boolean active = STATUS_ACTIVE.equalsIgnoreCase(entry.getStatus());
            BigDecimal debit = BigDecimal.ZERO;
            BigDecimal credit = BigDecimal.ZERO;
            if (active) {
                if (isDebitType(entry.getEntryType())) {
                    debit = entry.getAmount();
                    running = running.add(debit);
                    totalCharges = totalCharges.add(debit);
                } else if (isCreditType(entry.getEntryType())) {
                    credit = resolveAppliedCreditAmount(entry);
                    running = running.subtract(credit);
                    if (TYPE_PAYMENT.equalsIgnoreCase(entry.getEntryType())) {
                        totalPayments = totalPayments.add(credit);
                    } else if (TYPE_CREDIT_NOTE.equalsIgnoreCase(entry.getEntryType())) {
                        totalCreditNotes = totalCreditNotes.add(credit);
                    } else if (TYPE_RETURN.equalsIgnoreCase(entry.getEntryType())) {
                        totalReturns = totalReturns.add(credit);
                    }
                }
            }

            String orderCode = resolveOrderCode(entry.getProductionOrderId());
            ChargeMeta chargeMeta = TYPE_CHARGE.equalsIgnoreCase(entry.getEntryType())
                    ? chargeMetaById.get(entry.getId())
                    : null;
            LineAllocation allocation = allocationByEntryId.get(entry.getId());
            lines.add(CustomerAccountStatementLineResponse.builder()
                    .id(entry.getId())
                    .entryDate(entry.getEntryDate())
                    .collectionDate(entry.getCollectionDate())
                    .entryType(entry.getEntryType())
                    .movementConceptCode(entry.getMovementConceptCode())
                    .reference(entry.getReference())
                    .receiptNumber(entry.getReceiptNumber())
                    .description(entry.getDescription())
                    .paymentMethod(entry.getPaymentMethod())
                    .invoiceNumber(entry.getInvoiceNumber())
                    .documentNumber(entry.getDocumentNumber())
                    .returnVoucherNumber(entry.getReturnVoucherNumber())
                    .productionOrderCode(orderCode)
                    .productionOrderId(entry.getProductionOrderId())
                    .partialReleaseId(entry.getPartialReleaseId())
                    .productShipmentId(entry.getProductShipmentId())
                    .vendorShipmentNumber(entry.getVendorShipmentNumber())
                    .orderKind(resolveEntryOrderKind(entry, kindByOrderId))
                    .grossCollectedAmount(entry.getGrossCollectedAmount())
                    .paymentDiscountAmount(entry.getPaymentDiscountAmount())
                    .status(entry.getStatus())
                    .appliedToEntryId(entry.getAppliedToEntryId())
                    .reassignedFromEntryId(entry.getReassignedFromEntryId())
                    .chargeBalanceDue(chargeMeta != null ? chargeMeta.balanceDue() : null)
                    .dueDate(allocation != null ? allocation.dueDate() : null)
                    .allocatedCredit(allocation != null ? allocation.allocatedCredit() : null)
                    .lineOpenBalance(allocation != null ? allocation.lineOpenBalance() : null)
                    .debit(debit)
                    .credit(credit)
                    .runningBalance(active ? running.setScale(2, RoundingMode.HALF_UP) : null)
                    .build());
        }

        BigDecimal closingBalance = openingBalance
                .add(totalCharges)
                .subtract(totalPayments)
                .subtract(totalCreditNotes)
                .subtract(totalReturns)
                .setScale(2, RoundingMode.HALF_UP);
        AccountSplit closingSplit = splitBalance(closingBalance);
        KindSplit kindSplit = computeKindSplit(allActive);

        return CustomerAccountStatementResponse.builder()
                .customerId(customer.getId())
                .customerName(customer.getName())
                .legacyCode(customer.getLegacyCode())
                .nit(customer.getNit())
                .phone(customer.getPhone())
                .email(customer.getEmail())
                .address(customer.getAddress())
                .fromDate(from)
                .toDate(to)
                .openingBalance(openingBalance.setScale(2, RoundingMode.HALF_UP))
                .closingBalance(closingBalance)
                .closingBalanceDue(closingSplit.due())
                .closingCreditBalance(closingSplit.credit())
                .closingBalanceDueOpv(kindSplit.opvDue())
                .closingBalanceDueOpc(kindSplit.opcDue())
                .totalCharges(totalCharges.setScale(2, RoundingMode.HALF_UP))
                .totalPayments(totalPayments.setScale(2, RoundingMode.HALF_UP))
                .totalCreditNotes(totalCreditNotes.setScale(2, RoundingMode.HALF_UP))
                .totalReturns(totalReturns.setScale(2, RoundingMode.HALF_UP))
                .lines(lines)
                .build();
    }

    public CustomerAccountEntryResponse createEntry(Long customerId, CustomerAccountEntryRequest request)
            throws ResourceNotFoundException, BusinessException {
        CustomerEntity customer = lockCustomer(customerId);
        String entryType = normalizeEntryType(request.getEntryType());
        if (TYPE_CHARGE.equals(entryType)) {
            return createShipmentCharge(customer, request);
        }
        if (TYPE_CHARGE_ADJUSTMENT.equals(entryType)) {
            return createChargeAdjustment(customer, request);
        }
        return createCreditOrOpening(customer, request, entryType);
    }

    /** Envío despachado: ya salió (en tránsito) o ya fue recibido. Solo estos generan cuenta por cobrar. */
    static boolean isDispatchedStatus(String status) {
        if (status == null) {
            return false;
        }
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        return "SENT".equals(normalized) || "DELIVERED".equals(normalized)
                || "COMPLETED".equals(normalized) || "RECEIVED".equals(normalized);
    }

    /** Envío histórico creado por el script de relleno: sin líneas de producto ni inventario, cuenta como toda la orden. */
    public static boolean isHistoricalShipment(ProductShipmentEntity shipment) {
        return shipment != null && shipment.getNotes() != null && shipment.getNotes().contains(HISTORICAL_SHIPMENT_NOTE);
    }

    private static boolean isDispatched(ProductShipmentEntity shipment) {
        return shipment != null && isDispatchedStatus(shipment.getStatus());
    }

    /**
     * Reintento manual del cargo por despacho. Solo un envío ya despachado (SENT/DELIVERED) que quedó sin cargo.
     * El monto lo calcula el servidor; el cargo por orden completa ya no se crea.
     */
    private CustomerAccountEntryResponse createShipmentCharge(CustomerEntity customer, CustomerAccountEntryRequest request)
            throws ResourceNotFoundException, BusinessException {
        if (request.getProductionOrderId() == null) {
            throw new BusinessException("El cargo requiere una orden de producción.");
        }
        if (request.getProductShipmentId() == null) {
            throw new BusinessException("El cargo se genera por envío despachado. Indique el envío.");
        }
        ProductionOrderEntity order = resolveLinkedOrder(customer, request);
        ProductShipmentEntity shipment = productShipmentRepository.findById(request.getProductShipmentId())
                .orElseThrow(() -> new BusinessException("Envío no encontrado."));
        if (!order.getId().equals(shipment.getProductionOrderId())) {
            throw new BusinessException("El envío no pertenece a la orden indicada.");
        }
        if (!isDispatched(shipment)) {
            throw new BusinessException("Solo un envío despachado genera cargo. Estado actual: "
                    + trimToNull(shipment.getStatus()));
        }
        CustomerAccountEntryEntity saved = saveDispatchCharge(
                customer, order, shipment, request.getEntryDate(), request.getReference(),
                request.getDescription(), request.getInvoiceNumber(), request.getDocumentNumber());
        return toEntryResponse(saved);
    }

    /**
     * Cargo automático al despachar un envío. Un cargo por envío, por lo realmente enviado, y su costo de envío como
     * ajuste. Idempotente y silencioso: si no corresponde cargo (orden fuera de cartera LF, orden cancelada, orden con
     * cargo por orden completa anterior a este modelo, envío sin productos con precio) no hace nada y no bloquea el
     * despacho. El cargo por orden completa anterior queda recortado a lo despachado en {@link #visibleEntries}.
     */
    public Optional<CustomerAccountEntryEntity> createChargeForDispatchedShipment(Long shipmentId)
            throws BusinessException {
        ProductShipmentEntity shipment = shipmentId == null
                ? null
                : productShipmentRepository.findById(shipmentId).orElse(null);
        if (isDispatched(shipment) && isDirectSaleShipment(shipment)) {
            return createDirectSaleCharge(shipment);
        }
        if (!isDispatched(shipment) || shipment.getProductionOrderId() == null) {
            return Optional.empty();
        }
        ProductionOrderEntity order = productionOrderRepository.findById(shipment.getProductionOrderId()).orElse(null);
        if (order == null || order.getCustomerId() == null
                || "CANCELLED".equalsIgnoreCase(order.getStatus())
                || !isLfReceivableOrder(order)) {
            return Optional.empty();
        }
        CustomerEntity customer = customerRepository.findByIdForUpdate(order.getCustomerId()).orElse(null);
        if (customer == null) {
            return Optional.empty();
        }
        if (hasShipmentCharge(shipment.getId()) || hasOrderLevelCharge(order.getId())) {
            return Optional.empty();
        }
        if (quoteShipmentProducts(order, shipment).compareTo(BigDecimal.ZERO) <= 0) {
            log.warn("Envío {} despachado sin productos con precio: no se genera cargo.", shipment.getShipmentNumber());
            return Optional.empty();
        }
        LocalDate dispatchDate = shipment.getSentAt() != null ? shipment.getSentAt().toLocalDate() : LocalDate.now();
        return Optional.of(saveDispatchCharge(customer, order, shipment, dispatchDate, null, null, null, null));
    }

    /** Envío directo a un cliente de Luis Felipe (sin OP): el cliente y la cartera vienen del propio envío. */
    static boolean isDirectSaleShipment(ProductShipmentEntity shipment) {
        return shipment != null && shipment.getDirectSaleCustomerId() != null && shipment.getProductionOrderId() == null;
    }

    /** Productos del envío directo: precio congelado en cada línea por su cantidad. */
    private BigDecimal quoteDirectSaleProducts(ProductShipmentEntity shipment) {
        BigDecimal total = BigDecimal.ZERO;
        for (ProductShipmentDetailEntity detail : shipmentDetailRepository.findByShipmentId(shipment.getId())) {
            int qty = resolveShipmentDetailQuantity(detail);
            if (qty > 0 && detail.getUnitPrice() != null && detail.getUnitPrice().signum() > 0) {
                total = total.add(detail.getUnitPrice().multiply(BigDecimal.valueOf(qty)));
            }
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * Cargo del envío directo LF al despacharlo: mismo cargo por despacho que el de una OPV/OPC (cliente, cartera,
     * vence a los días de crédito desde la salida, costo de envío como ajuste aparte), pero sin orden.
     */
    private Optional<CustomerAccountEntryEntity> createDirectSaleCharge(ProductShipmentEntity shipment)
            throws BusinessException {
        CustomerEntity customer = customerRepository.findByIdForUpdate(shipment.getDirectSaleCustomerId()).orElse(null);
        if (customer == null || hasShipmentCharge(shipment.getId())) {
            return Optional.empty();
        }
        BigDecimal products = quoteDirectSaleProducts(shipment);
        if (products.signum() <= 0) {
            log.warn("Envío directo {} despachado sin productos con precio: no se genera cargo.",
                    shipment.getShipmentNumber());
            return Optional.empty();
        }
        Long userId = securityUtil.getCurrentUserId();
        LocalDate date = shipment.getSentAt() != null ? shipment.getSentAt().toLocalDate() : LocalDate.now();
        String shipmentNumber = trimToNull(shipment.getShipmentNumber());
        String kind = shipment.getDirectSaleKind() == null || shipment.getDirectSaleKind().isBlank()
                ? "OPV"
                : shipment.getDirectSaleKind().trim().toUpperCase(Locale.ROOT);
        CustomerAccountEntryEntity charge = saveLedgerEntry(CustomerAccountEntryEntity.builder()
                .customerId(customer.getId())
                .entryType(TYPE_CHARGE)
                .entryDate(date)
                .amount(products)
                .description(shipmentNumber != null ? "Envío directo " + shipmentNumber : "Envío directo")
                .invoiceNumber(shipmentNumber)
                .documentNumber(shipmentNumber)
                .productShipmentId(shipment.getId())
                .vendorShipmentNumber(shipmentNumber)
                .orderKind(kind)
                .status(STATUS_ACTIVE)
                .createdBy(userId)
                .updatedBy(userId)
                .build());
        BigDecimal shipping = actualShippingCost(shipment);
        if (shipping != null) {
            saveShippingAdjustment(charge, null, shipment, shipping, date, null, null);
        }
        return Optional.of(charge);
    }

    private boolean hasShipmentCharge(Long shipmentId) {
        return !entryRepository.findNonVoidChargesByProductShipmentId(shipmentId).isEmpty();
    }

    /** Cargo activo de la orden completa (modelo anterior: sin envío). */
    private boolean hasOrderLevelCharge(Long productionOrderId) {
        return entryRepository.findNonVoidChargesByProductionOrderId(productionOrderId).stream()
                .anyMatch(c -> c.getProductShipmentId() == null);
    }

    private BigDecimal quoteShipmentProducts(ProductionOrderEntity order, ProductShipmentEntity shipment) {
        List<ProductionOrderItemEntity> items = productionOrderItemRepository.findByProductionOrderId(order.getId());
        ProductionOrderPartialReleaseEntity release = shipment.getPartialReleaseId() == null
                ? null
                : partialReleaseRepository.findById(shipment.getPartialReleaseId()).orElse(null);
        BigDecimal products = estimateShipmentProductsSubtotal(order, items, release, shipment, false);
        if (products.signum() <= 0 && carriesWholeOrder(shipment)) {
            return estimateOrderItemsSubtotal(items, isLfReceivableOrder(order));
        }
        return products;
    }

    /**
     * Envío sin líneas de producto, sin empaques y sin parcial que es el único activo de su orden: es el documento de
     * toda la orden (así lo estima la cartera). No aplica a un envío solo de empaques ni a un parcial.
     */
    private boolean carriesWholeOrder(ProductShipmentEntity shipment) {
        if (shipment == null || shipment.getId() == null || shipment.getProductionOrderId() == null
                || shipment.getPartialReleaseId() != null) {
            return false;
        }
        if (shipment.getPackingItems() != null && !shipment.getPackingItems().isBlank()) {
            return false;
        }
        if (!shipmentDetailRepository.findByShipmentId(shipment.getId()).isEmpty()) {
            return false;
        }
        return productShipmentRepository.findByProductionOrderId(shipment.getProductionOrderId()).stream()
                .filter(other -> !shipment.getId().equals(other.getId()))
                .allMatch(other -> "CANCELLED".equalsIgnoreCase(other.getStatus()));
    }

    private CustomerAccountEntryEntity saveDispatchCharge(
            CustomerEntity customer,
            ProductionOrderEntity order,
            ProductShipmentEntity shipment,
            LocalDate entryDate,
            String reference,
            String description,
            String invoiceNumber,
            String documentNumber) throws BusinessException {
        if (hasShipmentCharge(shipment.getId())) {
            throw new BusinessException("Ya existe un cargo activo para este envío.");
        }
        if (hasOrderLevelCharge(order.getId())) {
            throw new BusinessException("La orden ya tiene un cargo por orden completa; su saldo se limita a lo "
                    + "despachado. Anule ese cargo si debe cobrarse por envío.");
        }
        BigDecimal products = quoteShipmentProducts(order, shipment);
        if (products.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException("El envío no tiene productos con precio; el cargo calculado debe ser mayor a cero.");
        }
        Long userId = securityUtil.getCurrentUserId();
        LocalDate date = entryDate != null ? entryDate : LocalDate.now();
        String shipmentNumber = trimToNull(shipment.getShipmentNumber());
        String documentEnvp = dispatchDocumentEnvp(order, shipment);
        CustomerAccountEntryEntity charge = saveLedgerEntry(CustomerAccountEntryEntity.builder()
                .customerId(customer.getId())
                .entryType(TYPE_CHARGE)
                .entryDate(date)
                .amount(products)
                .reference(trimToNull(reference))
                .description(trimToNull(firstNonBlank(description,
                        shipmentNumber != null ? "Despacho " + shipmentNumber : null)))
                .invoiceNumber(trimToNull(firstNonBlank(invoiceNumber, documentEnvp, shipmentNumber)))
                .documentNumber(trimToNull(firstNonBlank(documentNumber, order.getCode())))
                .productionOrderId(order.getId())
                .partialReleaseId(shipment.getPartialReleaseId())
                .productShipmentId(shipment.getId())
                .vendorShipmentNumber(trimToNull(documentEnvp))
                .orderKind(resolveOrderKind(order))
                .status(STATUS_ACTIVE)
                .createdBy(userId)
                .updatedBy(userId)
                .build());
        BigDecimal shipping = actualShippingCost(shipment);
        if (shipping != null) {
            saveShippingAdjustment(charge, order, shipment, shipping, date, reference, description);
        }
        return charge;
    }

    /**
     * Número con el que se cobra un despacho: el del envío que salió, que es el impreso en el documento que recibe el
     * cliente. El ENVP guardado en la orden es solo el de su primer envío y puede ser otro (número apartado antes del
     * correlativo por envío, un parcial posterior, un envío vuelto a generar tras anular). Los envíos de cinchos de
     * Luis Felipe se imprimen con su propio número (OPC-n-ENV-n) y así los busca cobranza; los numerados
     * ENVP-n-ENV-k (formato anterior) se cobran con el ENVP de la orden.
     */
    static String dispatchDocumentEnvp(ProductionOrderEntity order, ProductShipmentEntity shipment) {
        String shipmentNumber = shipment != null ? trimToNull(shipment.getShipmentNumber()) : null;
        if (shipmentNumber != null
                && shipmentNumber.toUpperCase(Locale.ROOT).matches("ENVP-[0-9]+|OPC-[0-9]+-ENV-[0-9]+")) {
            return shipmentNumber;
        }
        return order != null ? trimToNull(order.getVendorShipmentNumber()) : null;
    }

    private CustomerAccountEntryEntity saveShippingAdjustment(
            CustomerAccountEntryEntity charge,
            ProductionOrderEntity order,
            ProductShipmentEntity shipment,
            BigDecimal shipping,
            LocalDate entryDate,
            String reference,
            String description) throws BusinessException {
        Long userId = securityUtil.getCurrentUserId();
        return saveLedgerEntry(CustomerAccountEntryEntity.builder()
                .customerId(charge.getCustomerId())
                .entryType(TYPE_CHARGE_ADJUSTMENT)
                .entryDate(entryDate)
                .amount(shipping)
                .reference(trimToNull(reference))
                .description(trimToNull(description))
                .appliedToEntryId(charge.getId())
                .productionOrderId(order != null ? order.getId() : null)
                .partialReleaseId(shipment.getPartialReleaseId())
                .productShipmentId(shipment.getId())
                .vendorShipmentNumber(trimToNull(firstNonBlank(charge.getVendorShipmentNumber(),
                        order != null ? order.getVendorShipmentNumber() : null)))
                .orderKind(kindCopiedFromCharge(charge))
                .invoiceNumber(trimToNull(charge.getInvoiceNumber()))
                .documentNumber(trimToNull(firstNonBlank(charge.getDocumentNumber(),
                        order != null ? order.getCode() : null)))
                .status(STATUS_ACTIVE)
                .createdBy(userId)
                .updatedBy(userId)
                .build());
    }

    /**
     * Anula el cargo por despacho de un envío y su ajuste de envío (cancelar o revertir el despacho). Si el cargo ya
     * tiene pagos, notas de crédito o devoluciones aplicados no se anula nada: hay que anularlos o trasladarlos antes.
     */
    public void voidEntriesForShipment(Long shipmentId, String reason) throws BusinessException {
        List<CustomerAccountEntryEntity> charges = entryRepository.findNonVoidChargesByProductShipmentId(shipmentId);
        List<CustomerAccountEntryEntity> adjustments = entryRepository.findNonVoidAdjustmentsByProductShipmentId(shipmentId);
        if (charges.isEmpty() && adjustments.isEmpty()) {
            return;
        }
        Long customerId = !charges.isEmpty() ? charges.get(0).getCustomerId() : adjustments.get(0).getCustomerId();
        customerRepository.findByIdForUpdate(customerId);
        List<CustomerAccountEntryEntity> active = loadActiveEntries(customerId);
        Set<Long> chargeIds = charges.stream().map(CustomerAccountEntryEntity::getId).collect(Collectors.toSet());
        for (CustomerAccountEntryEntity charge : charges) {
            if (computeAppliedCredits(charge, active).signum() != 0) {
                throw new BusinessException("El envío ya tiene pagos, notas de crédito o devoluciones aplicados a su "
                        + "cargo. Anúlelos o trasládelos a otro cargo antes de cancelar o revertir el envío.");
            }
        }
        for (CustomerAccountEntryEntity adjustment : adjustments) {
            if (adjustment.getAppliedToEntryId() == null || chargeIds.contains(adjustment.getAppliedToEntryId())) {
                continue;
            }
            // Ajuste colgado de un cargo por orden completa: quitarlo no puede dejar créditos por encima del cargo.
            for (CustomerAccountEntryEntity parent : active) {
                if (!adjustment.getAppliedToEntryId().equals(parent.getId())) {
                    continue;
                }
                BigDecimal remaining = documentDebitTotal(parent, active).subtract(nz(adjustment.getAmount()));
                if (computeAppliedCredits(parent, active).compareTo(remaining) > 0) {
                    throw new BusinessException("El costo de envío ya está cubierto por pagos o créditos aplicados al "
                            + "cargo de la orden. Anúlelos o trasládelos antes de cancelar o revertir el envío.");
                }
            }
        }
        for (CustomerAccountEntryEntity adjustment : adjustments) {
            voidRow(adjustment, reason);
        }
        for (CustomerAccountEntryEntity charge : charges) {
            voidRow(charge, reason);
        }
    }

    private void voidRow(CustomerAccountEntryEntity entry, String reason) {
        Long userId = securityUtil.getCurrentUserId();
        entry.setStatus(STATUS_VOID);
        entry.setVoidedAt(LocalDateTime.now());
        entry.setVoidedBy(userId);
        entry.setVoidReason(trimToNull(reason));
        entry.setUpdatedBy(userId);
        entryRepository.save(entry);
    }

    private static BigDecimal nz(BigDecimal value) {
        return value != null ? value : BigDecimal.ZERO;
    }

    /**
     * Tras editar cantidades o costo de un envío ya despachado: recalcula su cargo y su ajuste de envío.
     * Rechaza el cambio si el nuevo monto quedaría por debajo de lo ya aplicado (pagos, NC, devoluciones).
     */
    public void syncShipmentEntries(Long shipmentId) throws BusinessException {
        ProductShipmentEntity shipment = productShipmentRepository.findById(shipmentId).orElse(null);
        boolean directSale = isDirectSaleShipment(shipment);
        if (!isDispatched(shipment) || (shipment.getProductionOrderId() == null && !directSale)) {
            return;
        }
        List<CustomerAccountEntryEntity> charges = entryRepository.findNonVoidChargesByProductShipmentId(shipmentId);
        List<CustomerAccountEntryEntity> adjustments = entryRepository.findNonVoidAdjustmentsByProductShipmentId(shipmentId);
        if (charges.isEmpty() && adjustments.isEmpty()) {
            return;
        }
        ProductionOrderEntity order = directSale
                ? null
                : productionOrderRepository.findById(shipment.getProductionOrderId()).orElse(null);
        if (order == null && !directSale) {
            return;
        }
        Long customerId = !charges.isEmpty() ? charges.get(0).getCustomerId() : adjustments.get(0).getCustomerId();
        customerRepository.findByIdForUpdate(customerId);
        List<CustomerAccountEntryEntity> active = loadActiveEntries(customerId);
        BigDecimal shipping = actualShippingCost(shipment);
        Long userId = securityUtil.getCurrentUserId();

        CustomerAccountEntryEntity charge = charges.isEmpty() ? null : charges.get(0);
        if (charge != null) {
            BigDecimal products = directSale ? quoteDirectSaleProducts(shipment) : quoteShipmentProducts(order, shipment);
            if (products.compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException("El envío quedaría sin productos con precio. Cancele el envío en lugar de editarlo.");
            }
            BigDecimal newTotal = products.add(shipping != null ? shipping : BigDecimal.ZERO);
            if (computeAppliedCredits(charge, active).compareTo(newTotal) > 0) {
                throw new BusinessException("El envío ya tiene pagos o créditos aplicados por más de su nuevo total (Q "
                        + newTotal.setScale(2, RoundingMode.HALF_UP) + "). Ajuste primero esos movimientos.");
            }
            if (charge.getAmount() == null || charge.getAmount().compareTo(products) != 0) {
                charge.setAmount(products);
                charge.setUpdatedBy(userId);
                entryRepository.save(charge);
            }
        }
        CustomerAccountEntryEntity adjustment = adjustments.isEmpty() ? null : adjustments.get(0);
        if (adjustment != null) {
            if (shipping == null) {
                voidRow(adjustment, "El envío ya no tiene costo de envío.");
            } else if (adjustment.getAmount() == null || adjustment.getAmount().compareTo(shipping) != 0) {
                adjustment.setAmount(shipping);
                adjustment.setUpdatedBy(userId);
                entryRepository.save(adjustment);
            }
        } else if (charge != null && shipping != null) {
            saveShippingAdjustment(charge, order, shipment, shipping, charge.getEntryDate(), null, null);
        }
    }

    /** Cotización del cargo por despacho de un envío (lo que el servidor guardaría). */
    @Transactional(readOnly = true)
    public OrderChargeQuoteResponse quoteShipmentCharge(Long shipmentId) throws ResourceNotFoundException {
        ProductShipmentEntity shipment = productShipmentRepository.findById(shipmentId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductShipment", shipmentId));
        if (shipment.getProductionOrderId() == null) {
            throw new ResourceNotFoundException("ProductionOrder", shipmentId);
        }
        ProductionOrderEntity order = productionOrderRepository.findById(shipment.getProductionOrderId())
                .orElseThrow(() -> new ResourceNotFoundException("ProductionOrder", shipment.getProductionOrderId()));
        BigDecimal products = quoteShipmentProducts(order, shipment);
        BigDecimal shipping = actualShippingCost(shipment);
        List<OrderChargeShippingLineResponse> lines = shipping == null
                ? List.of()
                : List.of(OrderChargeShippingLineResponse.builder()
                        .partialReleaseId(shipment.getPartialReleaseId())
                        .productShipmentId(shipment.getId())
                        .shipmentNumber(shipment.getShipmentNumber())
                        .shippingCost(shipping)
                        .build());
        BigDecimal shippingTotal = shipping != null ? shipping : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        return OrderChargeQuoteResponse.builder()
                .productionOrderId(order.getId())
                .orderCode(order.getCode())
                .orderKind(resolveOrderKind(order))
                .productsTotal(products)
                .shippingTotal(shippingTotal)
                .amount(products)
                .orderTotal(products.add(shippingTotal).setScale(2, RoundingMode.HALF_UP))
                .shippingLines(lines)
                .build();
    }

    /**
     * Un ajuste por envío real. El envío no entra al cargo: solo este débito, por el costo guardado en el envío.
     */
    private CustomerAccountEntryResponse createChargeAdjustment(CustomerEntity customer, CustomerAccountEntryRequest request)
            throws ResourceNotFoundException, BusinessException {
        if (request.getProductShipmentId() == null) {
            throw new BusinessException("El ajuste de envío requiere un envío real del parcial.");
        }
        ProductShipmentEntity shipment = productShipmentRepository.findById(request.getProductShipmentId())
                .orElseThrow(() -> new BusinessException("Envío no encontrado."));
        if (shipment.getProductionOrderId() == null) {
            throw new BusinessException("El envío no pertenece a una orden de producción.");
        }
        ProductionOrderEntity order = productionOrderRepository.findById(shipment.getProductionOrderId())
                .orElseThrow(() -> new ResourceNotFoundException("ProductionOrder", shipment.getProductionOrderId()));
        if (order.getCustomerId() == null || !order.getCustomerId().equals(customer.getId())) {
            throw new BusinessException("El envío no pertenece a este cliente.");
        }
        if ("CANCELLED".equalsIgnoreCase(order.getStatus())) {
            throw new BusinessException("No se puede vincular una orden cancelada.");
        }
        BigDecimal shipping = actualShippingCost(shipment);
        if (shipping == null) {
            throw new BusinessException("Este parcial no tiene un costo de envío real.");
        }
        if (!isDispatched(shipment)) {
            throw new BusinessException("Solo un envío despachado genera cargo. Estado actual: "
                    + trimToNull(shipment.getStatus()));
        }
        // El cargo del propio envío; si no tiene, el cargo por orden completa anterior a este modelo.
        CustomerAccountEntryEntity charge = entryRepository.findNonVoidChargesByProductShipmentId(shipment.getId()).stream()
                .filter(c -> customer.getId().equals(c.getCustomerId()))
                .findFirst()
                .orElse(null);
        if (charge == null) {
            charge = requireActiveOrderCharge(customer.getId(), order.getId());
        }
        if (!entryRepository.findNonVoidAdjustmentsByProductShipmentId(shipment.getId()).isEmpty()) {
            throw new BusinessException("Ya existe un ajuste de envío activo para este parcial.");
        }
        if (charge.getId() == null || order.getId() == null || shipment.getId() == null) {
            throw new BusinessException("El ajuste de envío requiere el envío y el cargo al que aplica.");
        }
        return toEntryResponse(saveShippingAdjustment(
                charge, order, shipment, shipping, request.getEntryDate(), request.getReference(), request.getDescription()));
    }

    private CustomerAccountEntryResponse createCreditOrOpening(
            CustomerEntity customer, CustomerAccountEntryRequest request, String entryType)
            throws ResourceNotFoundException, BusinessException {
        String conceptCode = trimToNull(request.getMovementConceptCode());
        ProductionOrderEntity linkedOrder = resolveLinkedOrder(customer, request);
        String orderKind = linkedOrder != null ? resolveOrderKind(linkedOrder) : null;

        validateDocumentLinks(entryType, request, linkedOrder);

        BigDecimal netAmount = resolveNetAmount(entryType, request);
        CustomerAccountEntryEntity chargeTarget = resolveAppliedCharge(customer.getId(), entryType, request);

        if (chargeTarget != null) {
            BigDecimal balanceDue = computeChargeBalanceDue(chargeTarget);
            BigDecimal appliedCredit = resolveAppliedCreditAmount(entryType, request, netAmount);
            if (appliedCredit.compareTo(balanceDue) > 0) {
                throw new BusinessException("El monto excede el saldo pendiente del documento (Q "
                        + balanceDue.setScale(2, RoundingMode.HALF_UP) + ").");
            }
        }

        validatePaymentFields(entryType, conceptCode, request, chargeTarget);

        Long productionOrderId = chargeTarget != null ? chargeTarget.getProductionOrderId() : request.getProductionOrderId();
        String storedKind = chargeTarget != null ? kindCopiedFromCharge(chargeTarget) : orderKind;
        ProductionOrderEntity orderForLabels = chargeTarget != null && chargeTarget.getProductionOrderId() != null
                ? productionOrderRepository.findById(chargeTarget.getProductionOrderId()).orElse(linkedOrder)
                : linkedOrder;

        Long userId = securityUtil.getCurrentUserId();
        String vendorShipmentNumber = resolveVendorShipmentNumber(request, orderForLabels, chargeTarget);
        String invoiceNumber = firstNonBlank(request.getInvoiceNumber(), vendorShipmentNumber, chargeTarget != null ? chargeTarget.getInvoiceNumber() : null);
        String documentNumber = firstNonBlank(
                request.getDocumentNumber(),
                orderForLabels != null ? orderForLabels.getCode() : null,
                chargeTarget != null ? chargeTarget.getDocumentNumber() : null);

        CustomerAccountEntryEntity saved = saveLedgerEntry(CustomerAccountEntryEntity.builder()
                .customerId(customer.getId())
                .entryType(entryType)
                .entryDate(request.getEntryDate())
                .amount(netAmount)
                .reference(firstNonBlank(request.getReference(), request.getReceiptNumber()))
                .description(trimToNull(request.getDescription()))
                .paymentMethod(resolvePaymentMethod(entryType, conceptCode, request))
                .movementConceptCode(conceptCode)
                .receiptNumber(trimToNull(request.getReceiptNumber()))
                .collectionDate(request.getCollectionDate())
                .paymentDiscountAmount(scaleOrNull(request.getPaymentDiscountAmount()))
                .paymentDiscountPercent(scalePercentOrNull(request.getPaymentDiscountPercent()))
                .grossCollectedAmount(scaleOrNull(request.getGrossCollectedAmount()))
                .appliedToEntryId(chargeTarget != null ? chargeTarget.getId() : null)
                .invoiceNumber(trimToNull(invoiceNumber))
                .documentNumber(trimToNull(documentNumber))
                .returnVoucherNumber(trimToNull(request.getReturnVoucherNumber()))
                .returnDate(request.getReturnDate())
                .returnReason(trimToNull(request.getReturnReason()))
                .productionOrderId(productionOrderId)
                .partialReleaseId(request.getPartialReleaseId())
                .productShipmentId(request.getProductShipmentId())
                .vendorShipmentNumber(trimToNull(vendorShipmentNumber))
                .orderKind(storedKind)
                .status(STATUS_ACTIVE)
                .createdBy(userId)
                .updatedBy(userId)
                .build());
        return toEntryResponse(saved);
    }

    /**
     * Aplica descuento comercial y/o descarga parcial a un documento en una sola transacción.
     */
    public CustomerAccountDocumentSettlementResponse createDocumentSettlement(
            Long customerId,
            CustomerAccountDocumentSettlementRequest request) throws ResourceNotFoundException, BusinessException {
        loadCustomer(customerId);
        if (request.getAppliedToEntryId() == null) {
            throw new BusinessException("Debe seleccionar un documento con saldo pendiente.");
        }

        CustomerAccountEntryEntity charge = entryRepository.findById(request.getAppliedToEntryId())
                .orElseThrow(() -> new BusinessException("Cargo vinculado no encontrado."));
        if (!customerId.equals(charge.getCustomerId())) {
            throw new BusinessException("El cargo no pertenece a este cliente.");
        }
        if (!TYPE_CHARGE.equalsIgnoreCase(charge.getEntryType()) || !STATUS_ACTIVE.equalsIgnoreCase(charge.getStatus())) {
            throw new BusinessException("Solo se puede liquidar un cargo activo.");
        }

        BigDecimal initialBalance = computeChargeBalanceDue(charge);
        if (initialBalance.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException("El documento no tiene saldo pendiente.");
        }

        BigDecimal commercialDiscount = resolveCommercialDiscount(request, initialBalance);
        BigDecimal paymentGross = request.getPaymentGross() != null
                ? request.getPaymentGross().setScale(2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;
        if (paymentGross.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException("El monto de descarga no puede ser negativo.");
        }

        BigDecimal totalApplied = commercialDiscount.add(paymentGross);
        if (totalApplied.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException("Indique un descuento comercial y/o un monto de descarga.");
        }
        if (totalApplied.compareTo(initialBalance) > 0) {
            throw new BusinessException("Descuento + descarga exceden el saldo pendiente (Q "
                    + initialBalance.setScale(2, RoundingMode.HALF_UP) + ").");
        }

        if (paymentGross.compareTo(BigDecimal.ZERO) > 0) {
            if (trimToNull(request.getReceiptNumber()) == null) {
                throw new BusinessException("El número de recibo es obligatorio cuando hay descarga.");
            }
            if (request.getCollectionDate() == null) {
                throw new BusinessException("La fecha de cobro es obligatoria cuando hay descarga.");
            }
        }

        List<CustomerAccountEntryResponse> createdEntries = new ArrayList<>();
        String userNote = trimToNull(request.getNotes());
        String invoiceNumber = firstNonBlank(request.getInvoiceNumber(), charge.getInvoiceNumber(), charge.getVendorShipmentNumber());
        String documentNumber = firstNonBlank(request.getDocumentNumber(), charge.getDocumentNumber());

        if (commercialDiscount.compareTo(BigDecimal.ZERO) > 0) {
            CustomerAccountEntryRequest creditReq = new CustomerAccountEntryRequest();
            creditReq.setEntryType(TYPE_CREDIT_NOTE);
            creditReq.setMovementConceptCode(CONCEPT_CREDIT_NOTE);
            creditReq.setEntryDate(request.getEntryDate());
            creditReq.setAmount(commercialDiscount);
            creditReq.setGrossCollectedAmount(commercialDiscount);
            creditReq.setAppliedToEntryId(charge.getId());
            creditReq.setInvoiceNumber(invoiceNumber);
            creditReq.setDocumentNumber(documentNumber);
            creditReq.setVendorShipmentNumber(firstNonBlank(request.getVendorShipmentNumber(), charge.getVendorShipmentNumber()));
            creditReq.setProductionOrderId(firstNonNull(request.getProductionOrderId(), charge.getProductionOrderId()));
            creditReq.setPartialReleaseId(firstNonNull(request.getPartialReleaseId(), charge.getPartialReleaseId()));
            creditReq.setProductShipmentId(firstNonNull(request.getProductShipmentId(), charge.getProductShipmentId()));
            creditReq.setDescription(userNote != null ? userNote : "Descuento comercial documento");
            createdEntries.add(createEntry(customerId, creditReq));
        }

        BigDecimal paymentNet = BigDecimal.ZERO;
        BigDecimal paymentDiscountAtCollection = BigDecimal.ZERO;
        if (paymentGross.compareTo(BigDecimal.ZERO) > 0) {
            CustomerAccountEntryRequest paymentReq = new CustomerAccountEntryRequest();
            paymentReq.setEntryType(TYPE_PAYMENT);
            paymentReq.setMovementConceptCode(CONCEPT_DISCHARGE);
            paymentReq.setEntryDate(request.getEntryDate());
            paymentReq.setGrossCollectedAmount(paymentGross);
            paymentReq.setPaymentDiscountAmount(request.getPaymentDiscountAmount());
            paymentReq.setPaymentDiscountPercent(request.getPaymentDiscountPercent());
            paymentReq.setReceiptNumber(trimToNull(request.getReceiptNumber()));
            paymentReq.setReference(trimToNull(request.getReceiptNumber()));
            paymentReq.setCollectionDate(request.getCollectionDate());
            paymentReq.setPaymentMethod(trimToNull(request.getPaymentMethod()) != null
                    ? request.getPaymentMethod()
                    : "EFECTIVO");
            paymentReq.setAppliedToEntryId(charge.getId());
            paymentReq.setInvoiceNumber(invoiceNumber);
            paymentReq.setDocumentNumber(documentNumber);
            paymentReq.setVendorShipmentNumber(firstNonBlank(request.getVendorShipmentNumber(), charge.getVendorShipmentNumber()));
            paymentReq.setProductionOrderId(firstNonNull(request.getProductionOrderId(), charge.getProductionOrderId()));
            paymentReq.setPartialReleaseId(firstNonNull(request.getPartialReleaseId(), charge.getPartialReleaseId()));
            paymentReq.setProductShipmentId(firstNonNull(request.getProductShipmentId(), charge.getProductShipmentId()));
            paymentReq.setReturnVoucherNumber(trimToNull(request.getReturnVoucherNumber()));
            paymentReq.setReturnDate(request.getReturnDate());
            paymentReq.setDescription(userNote != null ? userNote : "Descarga parcial documento");
            paymentNet = resolveNetAmount(TYPE_PAYMENT, paymentReq);
            paymentReq.setAmount(paymentNet);
            paymentDiscountAtCollection = paymentReq.getPaymentDiscountAmount() != null
                    ? paymentReq.getPaymentDiscountAmount()
                    : BigDecimal.ZERO;
            createdEntries.add(createEntry(customerId, paymentReq));
        }

        BigDecimal finalBalance = computeChargeBalanceDue(charge);
        return CustomerAccountDocumentSettlementResponse.builder()
                .appliedToEntryId(charge.getId())
                .initialBalance(initialBalance.setScale(2, RoundingMode.HALF_UP))
                .commercialDiscount(commercialDiscount.setScale(2, RoundingMode.HALF_UP))
                .balanceAfterDiscount(initialBalance.subtract(commercialDiscount).max(BigDecimal.ZERO)
                        .setScale(2, RoundingMode.HALF_UP))
                .paymentGross(paymentGross.setScale(2, RoundingMode.HALF_UP))
                .paymentNet(paymentNet.setScale(2, RoundingMode.HALF_UP))
                .paymentDiscountAtCollection(paymentDiscountAtCollection.setScale(2, RoundingMode.HALF_UP))
                .finalBalance(finalBalance.setScale(2, RoundingMode.HALF_UP))
                .entries(createdEntries)
                .build();
    }

    private BigDecimal resolveCommercialDiscount(CustomerAccountDocumentSettlementRequest request, BigDecimal balance) {
        if (request.getDiscountAmount() != null && request.getDiscountAmount().compareTo(BigDecimal.ZERO) > 0) {
            return request.getDiscountAmount().setScale(2, RoundingMode.HALF_UP);
        }
        if (request.getDiscountPercent() != null && request.getDiscountPercent().compareTo(BigDecimal.ZERO) > 0) {
            return balance.multiply(request.getDiscountPercent())
                    .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        }
        return BigDecimal.ZERO;
    }

    public CustomerAccountEntryResponse voidEntry(Long entryId, CustomerAccountEntryVoidRequest request)
            throws ResourceNotFoundException, BusinessException {
        Long customerId = entryRepository.findCustomerIdById(entryId)
                .orElseThrow(() -> new ResourceNotFoundException("CustomerAccountEntry", entryId));
        lockCustomer(customerId);
        CustomerAccountEntryEntity entry = entryRepository.findById(entryId)
                .orElseThrow(() -> new ResourceNotFoundException("CustomerAccountEntry", entryId));
        if (STATUS_VOID.equalsIgnoreCase(entry.getStatus())) {
            throw new BusinessException("El movimiento ya está anulado.");
        }
        if (TYPE_CHARGE.equalsIgnoreCase(entry.getEntryType())) {
            reassignVoidedChargeDependents(entry, request.getReassignToChargeId(), request.getVoidReason());
        }
        entry.setStatus(STATUS_VOID);
        entry.setVoidedAt(LocalDateTime.now());
        entry.setVoidedBy(securityUtil.getCurrentUserId());
        entry.setVoidReason(request.getVoidReason().trim());
        entry.setUpdatedBy(securityUtil.getCurrentUserId());
        return toEntryResponse(entryRepository.save(entry));
    }

    /**
     * Pagos, notas de crédito y devoluciones del cargo anulado pasan a otro cargo activo.
     * Los ajustes de envío solo pasan si el destino es de la misma orden. Nada se escribe si la validación falla.
     */
    private void reassignVoidedChargeDependents(
            CustomerAccountEntryEntity charge, Long reassignToChargeId, String voidReason)
            throws BusinessException {
        List<CustomerAccountEntryEntity> active = loadActiveEntries(charge.getCustomerId());
        List<CustomerAccountEntryEntity> credits = active.stream()
                .filter(entry -> charge.getId().equals(entry.getAppliedToEntryId()))
                .filter(entry -> isCreditType(entry.getEntryType()))
                .toList();
        List<CustomerAccountEntryEntity> adjustments = active.stream()
                .filter(entry -> isActiveAdjustmentOf(charge, entry))
                .toList();
        if (credits.isEmpty() && adjustments.isEmpty()) {
            return;
        }
        if (!credits.isEmpty() && reassignToChargeId == null) {
            throw new BusinessException(
                    "Este cargo tiene pagos, notas de crédito o devoluciones activos. Indique el cargo al que deben trasladarse.");
        }
        if (!adjustments.isEmpty() && reassignToChargeId == null) {
            throw new BusinessException(
                    "Este cargo tiene ajustes de envío activos. Anúlelos primero; solo pueden pasar a un cargo de la misma orden.");
        }
        if (reassignToChargeId == null) {
            return;
        }
        if (reassignToChargeId.equals(charge.getId())) {
            throw new BusinessException("El cargo destino no puede ser el mismo movimiento.");
        }
        CustomerAccountEntryEntity target = entryRepository.findById(reassignToChargeId)
                .orElseThrow(() -> new BusinessException("Cargo destino no encontrado."));
        if (!charge.getCustomerId().equals(target.getCustomerId())) {
            throw new BusinessException("El cargo destino no pertenece a este cliente.");
        }
        if (!TYPE_CHARGE.equalsIgnoreCase(target.getEntryType()) || !STATUS_ACTIVE.equalsIgnoreCase(target.getStatus())) {
            throw new BusinessException("El cargo destino debe ser un cargo activo.");
        }
        if (!adjustments.isEmpty() && !Objects.equals(charge.getProductionOrderId(), target.getProductionOrderId())) {
            throw new BusinessException(
                    "Este cargo tiene ajustes de envío activos. Anúlelos primero; solo pueden pasar a un cargo de la misma orden.");
        }
        BigDecimal moved = credits.stream()
                .map(this::resolveAppliedCreditAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal available = reassignmentRoom(target, active, adjustments);
        if (moved.compareTo(available) > 0) {
            throw new BusinessException("El monto a trasladar (Q " + moved.setScale(2, RoundingMode.HALF_UP)
                    + ") supera el saldo pendiente del cargo destino (Q " + available.setScale(2, RoundingMode.HALF_UP) + ").");
        }
        String kind = kindCopiedFromCharge(target);
        Long userId = securityUtil.getCurrentUserId();
        for (CustomerAccountEntryEntity credit : credits) {
            credit.setAppliedToEntryId(target.getId());
            credit.setProductionOrderId(target.getProductionOrderId());
            credit.setOrderKind(kind);
            traceReassignment(credit, charge.getId(), voidReason);
            credit.setUpdatedBy(userId);
            entryRepository.save(credit);
        }
        for (CustomerAccountEntryEntity adjustment : adjustments) {
            adjustment.setAppliedToEntryId(target.getId());
            adjustment.setProductionOrderId(target.getProductionOrderId());
            adjustment.setOrderKind(kind);
            traceReassignment(adjustment, charge.getId(), voidReason);
            adjustment.setUpdatedBy(userId);
            entryRepository.save(adjustment);
        }
    }

    /**
     * Room on the target after the adjustments that move with this void:
     * target charge + its adjustments + moved adjustments − credits already on the target.
     */
    private BigDecimal reassignmentRoom(
            CustomerAccountEntryEntity target,
            List<CustomerAccountEntryEntity> active,
            List<CustomerAccountEntryEntity> movedAdjustments) {
        BigDecimal room = target.getAmount() != null ? target.getAmount() : BigDecimal.ZERO;
        for (CustomerAccountEntryEntity entry : active) {
            if (isActiveAdjustmentOf(target, entry) && entry.getAmount() != null) {
                room = room.add(entry.getAmount());
            }
            if (target.getId().equals(entry.getAppliedToEntryId()) && isCreditType(entry.getEntryType())) {
                room = room.subtract(resolveAppliedCreditAmount(entry));
            }
        }
        for (CustomerAccountEntryEntity adjustment : movedAdjustments) {
            if (adjustment.getAmount() != null) {
                room = room.add(adjustment.getAmount());
            }
        }
        return room.setScale(2, RoundingMode.HALF_UP);
    }

    /** Keeps the first original charge. Later moves only append the void reason. */
    private static void traceReassignment(CustomerAccountEntryEntity row, Long originalChargeId, String voidReason) {
        if (row.getReassignedFromEntryId() == null) {
            row.setReassignedFromEntryId(originalChargeId);
        }
        String reason = trimToNull(voidReason);
        if (reason == null) {
            return;
        }
        String description = trimToNull(row.getDescription());
        row.setDescription(description == null ? reason : description + "\n" + reason);
    }

    @Transactional(readOnly = true)
    public List<LfSalesDocumentResponse> getLfDocuments(Long customerId, boolean withBalance) throws ResourceNotFoundException {
        loadCustomer(customerId);
        List<CustomerAccountEntryEntity> entries = loadVisibleEntries(customerId);

        return productionOrderRepository.findByCustomerId(customerId).stream()
                .filter(this::isLfReceivableOrder)
                .sorted(Comparator.comparing(ProductionOrderEntity::getCreatedAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .map(order -> toLfDocument(order, entries, withBalance))
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<LfReceivableDocumentResponse> getReceivableDocuments(Long customerId, String orderKindFilter)
            throws ResourceNotFoundException {
        loadCustomer(customerId);
        List<CustomerAccountEntryEntity> entries = loadVisibleEntries(customerId);
        String kindFilter = orderKindFilter != null && !orderKindFilter.isBlank()
                ? orderKindFilter.trim().toUpperCase(Locale.ROOT)
                : null;

        return entries.stream()
                .filter(e -> TYPE_CHARGE.equalsIgnoreCase(e.getEntryType()))
                .map(charge -> toReceivableDocument(charge, entries))
                .filter(doc -> doc.getBalanceDue() != null && doc.getBalanceDue().compareTo(BigDecimal.ZERO) > 0)
                .filter(doc -> kindFilter == null || kindFilter.equals(doc.getOrderKind()))
                .sorted(Comparator.comparing(LfReceivableDocumentResponse::getDueDate, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(LfReceivableDocumentResponse::getInvoiceNumber, Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER)))
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<CustomerAccountReceivableSearchResponse> searchReceivables(
            String search,
            String orderKind,
            String chargeStatus,
            Boolean hasCharge,
            Boolean hasPayment,
            String regionCode,
            Integer routeNumber,
            String routeLocationCode,
            boolean allOrderTypes,
            int limit) {
        int maxResults = limit > 0 ? Math.min(limit, 5000) : 200;
        String searchNorm = search != null ? search.trim().toLowerCase(Locale.ROOT) : "";
        String kindFilter = orderKind != null && !orderKind.isBlank()
                ? orderKind.trim().toUpperCase(Locale.ROOT)
                : null;
        String statusFilter = chargeStatus != null && !chargeStatus.isBlank()
                ? chargeStatus.trim().toUpperCase(Locale.ROOT)
                : null;
        String regionFilter = regionCode != null && !regionCode.isBlank()
                ? regionCode.trim().toUpperCase(Locale.ROOT)
                : null;
        String routeCodeFilter = routeLocationCode != null && !routeLocationCode.isBlank()
                ? routeLocationCode.trim().toUpperCase(Locale.ROOT)
                : null;

        Map<Long, CustomerEntity> customersById = customerRepository.findAll().stream()
                .collect(Collectors.toMap(CustomerEntity::getId, c -> c, (a, b) -> a));
        Map<Long, List<CustomerAccountEntryEntity>> entriesByCustomer = visibleEntries(entryRepository.findAll().stream()
                .filter(e -> STATUS_ACTIVE.equalsIgnoreCase(e.getStatus()))
                .toList()).stream()
                .collect(Collectors.groupingBy(CustomerAccountEntryEntity::getCustomerId));

        List<CustomerAccountReceivableSearchResponse> results = new ArrayList<>();
        List<ProductionOrderEntity> orders = allOrderTypes
                ? productionOrderRepository.findOrdersWithCustomer()
                : productionOrderRepository.findAll().stream()
                        .filter(this::isLfReceivableOrder)
                        .filter(o -> o.getCustomerId() != null)
                        .toList();

        for (ProductionOrderEntity order : orders) {
            if (order.getCustomerId() == null) {
                continue;
            }
            if ("CANCELLED".equalsIgnoreCase(order.getStatus())) {
                continue;
            }
            CustomerEntity customer = customersById.get(order.getCustomerId());
            if (customer == null) {
                continue;
            }

            RouteMeta routeMeta = resolveRouteMeta(customer.getRouteLocationCode());
            if (!matchesRouteFilters(routeMeta, customer, regionFilter, routeNumber, routeCodeFilter)) {
                continue;
            }

            String orderKindValue = resolveOrderKind(order);
            if (!allOrderTypes && kindFilter != null && !kindFilter.equals(orderKindValue)) {
                continue;
            }
            if (allOrderTypes && kindFilter != null && !kindFilter.equals(orderKindValue)) {
                continue;
            }

            List<CustomerAccountEntryEntity> entries = entriesByCustomer.getOrDefault(customer.getId(), List.of());
            for (ReceivableSlot slot : collectReceivableSlots(order)) {
                appendReceivableSearchRow(
                        results, customer, routeMeta, order, slot.release(), slot.shipment(), entries,
                        searchNorm, statusFilter, hasCharge, hasPayment);
            }
        }

        Set<Long> coveredChargeIds = results.stream()
                .map(CustomerAccountReceivableSearchResponse::getChargeEntryId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        for (Map.Entry<Long, List<CustomerAccountEntryEntity>> bucket : entriesByCustomer.entrySet()) {
            CustomerEntity customer = customersById.get(bucket.getKey());
            if (customer == null) {
                continue;
            }
            RouteMeta routeMeta = resolveRouteMeta(customer.getRouteLocationCode());
            if (!matchesRouteFilters(routeMeta, customer, regionFilter, routeNumber, routeCodeFilter)) {
                continue;
            }
            for (CustomerAccountEntryEntity charge : bucket.getValue()) {
                if (!TYPE_CHARGE.equalsIgnoreCase(charge.getEntryType())) {
                    continue;
                }
                if (coveredChargeIds.contains(charge.getId())) {
                    continue;
                }
                appendOrphanChargeRow(
                        results, customer, routeMeta, charge, bucket.getValue(),
                        kindFilter, searchNorm, statusFilter, hasCharge, hasPayment, allOrderTypes);
            }
        }

        results.sort(Comparator
                .comparing((CustomerAccountReceivableSearchResponse r) ->
                        DeliveryRouteCatalog.regionSortOrder(resolveRouteMeta(r.getRouteLocationCode()).regionCode()))
                .thenComparing(r -> {
                    RouteMeta meta = resolveRouteMeta(r.getRouteLocationCode());
                    return meta.routeNumber() == null ? 999 : meta.routeNumber();
                })
                .thenComparing(r -> r.getRouteLocationCode() == null ? "ZZZZ" : r.getRouteLocationCode())
                .thenComparing(r -> Optional.ofNullable(r.getShipmentNumber()).orElse(""), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(r -> Optional.ofNullable(r.getCustomerName()).orElse(""), String.CASE_INSENSITIVE_ORDER));

        if (results.size() > maxResults) {
            return results.subList(0, maxResults);
        }
        return results;
    }

    private record ReceivableSlot(ProductionOrderPartialReleaseEntity release, ProductShipmentEntity shipment) {}

    private List<ReceivableSlot> collectReceivableSlots(ProductionOrderEntity order) {
        List<ProductionOrderPartialReleaseEntity> releases =
                partialReleaseRepository.findByProductionOrderIdOrderBySequenceNumAsc(order.getId());
        List<ProductShipmentEntity> allShipments = productShipmentRepository.findByProductionOrderId(order.getId());
        Set<Long> usedShipmentIds = new HashSet<>();
        List<ReceivableSlot> slots = new ArrayList<>();

        // La cartera solo tiene filas de envíos despachados (SENT/DELIVERED): lo que no salió no se debe.
        for (ProductionOrderPartialReleaseEntity release : releases) {
            for (ProductShipmentEntity shipment : allShipments) {
                if (Objects.equals(shipment.getPartialReleaseId(), release.getId())) {
                    usedShipmentIds.add(shipment.getId());
                    if (isDispatched(shipment)) {
                        slots.add(new ReceivableSlot(release, shipment));
                    }
                }
            }
        }

        for (ProductShipmentEntity shipment : allShipments) {
            if (usedShipmentIds.contains(shipment.getId()) || !isDispatched(shipment)) {
                continue;
            }
            ProductionOrderPartialReleaseEntity release = null;
            if (shipment.getPartialReleaseId() != null) {
                release = partialReleaseRepository.findById(shipment.getPartialReleaseId()).orElse(null);
            }
            usedShipmentIds.add(shipment.getId());
            slots.add(new ReceivableSlot(release, shipment));
        }
        return slots;
    }

    private boolean matchesRouteFilters(
            RouteMeta routeMeta,
            CustomerEntity customer,
            String regionFilter,
            Integer routeNumber,
            String routeCodeFilter) {
        if (regionFilter != null) {
            if (routeMeta.regionCode() == null || !regionFilter.equals(routeMeta.regionCode())) {
                return false;
            }
        }
        if (routeNumber != null) {
            if (routeMeta.routeNumber() == null || !routeNumber.equals(routeMeta.routeNumber())) {
                return false;
            }
        }
        if (routeCodeFilter != null) {
            String customerCode = customer.getRouteLocationCode() != null
                    ? customer.getRouteLocationCode().trim().toUpperCase(Locale.ROOT)
                    : null;
            if (!routeCodeFilter.equals(customerCode)) {
                return false;
            }
        }
        return true;
    }

    private void appendOrphanChargeRow(
            List<CustomerAccountReceivableSearchResponse> results,
            CustomerEntity customer,
            RouteMeta routeMeta,
            CustomerAccountEntryEntity charge,
            List<CustomerAccountEntryEntity> entries,
            String kindFilter,
            String searchNorm,
            String statusFilter,
            Boolean hasCharge,
            Boolean hasPayment,
            boolean allOrderTypes) {
        ProductionOrderEntity order = charge.getProductionOrderId() != null
                ? productionOrderRepository.findById(charge.getProductionOrderId()).orElse(null)
                : null;
        if (order != null && !isLfReceivableOrder(order) && !allOrderTypes) {
            return;
        }
        if (order != null && "CANCELLED".equalsIgnoreCase(order.getStatus())) {
            return;
        }
        if (charge.getAmount() == null || charge.getAmount().signum() <= 0) {
            // Cargo por orden completa recortado a cero: todavía no se despachó nada de esa orden.
            return;
        }

        // Prefer live classification so MARCAS → GCF even if entry was saved as OPV before.
        String orderKind = order != null ? resolveOrderKind(order) : charge.getOrderKind();
        if (kindFilter != null && (orderKind == null || !kindFilter.equalsIgnoreCase(orderKind))) {
            return;
        }

        ProductShipmentEntity shipment = charge.getProductShipmentId() != null
                ? productShipmentRepository.findById(charge.getProductShipmentId()).orElse(null)
                : null;
        ProductionOrderPartialReleaseEntity release = charge.getPartialReleaseId() != null
                ? partialReleaseRepository.findById(charge.getPartialReleaseId()).orElse(null)
                : null;

        BigDecimal appliedCredits = computeAppliedCredits(charge, entries);
        BigDecimal documentTotal = documentDebitTotal(charge, entries);
        BigDecimal balanceDue = computeChargeBalanceDue(charge, entries);
        String status = resolveChargeStatus(Optional.of(charge), balanceDue, documentTotal);
        boolean paid = "PARTIAL".equals(status) || "PAID".equals(status);

        if (!matchesReceivableRowSearch(customer, order, release, shipment, charge, searchNorm)) {
            return;
        }
        if (!matchesChargeStatusFilter(status, statusFilter, hasCharge, hasPayment)) {
            return;
        }

        String shipmentNumber = shipment != null
                ? shipment.getShipmentNumber()
                : firstNonBlank(charge.getVendorShipmentNumber(), order != null ? order.getVendorShipmentNumber() : null);

        results.add(CustomerAccountReceivableSearchResponse.builder()
                .customerId(customer.getId())
                .customerName(customer.getName())
                .legacyCode(customer.getLegacyCode())
                .nit(customer.getNit())
                .routeLocationCode(customer.getRouteLocationCode())
                .routeLocationLabel(routeMeta.label())
                .productionOrderId(charge.getProductionOrderId())
                .orderCode(order != null ? order.getCode() : charge.getDocumentNumber())
                .orderKind(orderKind)
                .orderType(order != null ? order.getOrderType() : null)
                .productShipmentId(charge.getProductShipmentId())
                .shipmentNumber(shipmentNumber)
                .vendorShipmentNumber(order != null ? order.getVendorShipmentNumber() : charge.getVendorShipmentNumber())
                .partialReleaseId(charge.getPartialReleaseId())
                .partialReleaseLabel(release != null ? release.getLabel() : null)
                .documentLevel(shipment != null ? "SHIPMENT" : "CHARGE")
                .chargeEntryId(charge.getId())
                .invoiceNumber(charge.getInvoiceNumber())
                .chargeStatus(status)
                .chargedAmount(documentTotal)
                .appliedCredits(appliedCredits)
                .balanceDue(balanceDue)
                .estimatedTotal(order != null ? estimateReceivableDocumentTotal(order, release, shipment) : charge.getAmount())
                .hasCharge(true)
                .hasPayment(paid)
                .chargeDate(charge.getEntryDate())
                .build());
    }

    private void appendReceivableSearchRow(
            List<CustomerAccountReceivableSearchResponse> results,
            CustomerEntity customer,
            RouteMeta routeMeta,
            ProductionOrderEntity order,
            ProductionOrderPartialReleaseEntity release,
            ProductShipmentEntity shipment,
            List<CustomerAccountEntryEntity> entries,
            String searchNorm,
            String statusFilter,
            Boolean hasCharge,
            Boolean hasPayment) {
        OrderChargeState orderCharge = orderChargeState(entries, order.getId(), shipment != null ? shipment.getId() : null);
        Optional<CustomerAccountEntryEntity> chargeOpt = orderCharge.charge();
        if ("NONE".equals(orderCharge.status())) {
            chargeOpt = Optional.empty();
        }
        BigDecimal chargedAmount = orderCharge.documentTotal();
        BigDecimal appliedCredits = chargeOpt.map(c -> computeAppliedCredits(c, entries)).orElse(BigDecimal.ZERO);
        BigDecimal balanceDue = orderCharge.balanceDue();
        String status = orderCharge.status();
        boolean charged = chargeOpt.isPresent();
        boolean paid = "PARTIAL".equals(status) || "PAID".equals(status);

        if (!matchesReceivableRowSearch(customer, order, release, shipment, chargeOpt.orElse(null), searchNorm)) {
            return;
        }
        if (!matchesChargeStatusFilter(status, statusFilter, hasCharge, hasPayment)) {
            return;
        }

        String shipmentNumber = shipment != null
                ? shipment.getShipmentNumber()
                : order.getVendorShipmentNumber();
        String documentLevel = shipment != null ? "SHIPMENT" : "ORDER";
        BigDecimal estimatedTotal = estimateReceivableDocumentTotal(order, release, shipment);

        results.add(CustomerAccountReceivableSearchResponse.builder()
                .customerId(customer.getId())
                .customerName(customer.getName())
                .legacyCode(customer.getLegacyCode())
                .nit(customer.getNit())
                .routeLocationCode(customer.getRouteLocationCode())
                .routeLocationLabel(routeMeta.label())
                .productionOrderId(order.getId())
                .orderCode(order.getCode())
                .orderKind(resolveOrderKind(order))
                .orderType(order.getOrderType())
                .productShipmentId(shipment != null ? shipment.getId() : null)
                .shipmentNumber(shipmentNumber)
                .vendorShipmentNumber(order.getVendorShipmentNumber())
                .partialReleaseId(release != null ? release.getId() : null)
                .partialReleaseLabel(release != null ? release.getLabel() : null)
                .documentLevel(documentLevel)
                .chargeEntryId(chargeOpt.map(CustomerAccountEntryEntity::getId).orElse(null))
                .invoiceNumber(chargeOpt.map(CustomerAccountEntryEntity::getInvoiceNumber).orElse(null))
                .chargeStatus(status)
                .chargedAmount(charged ? chargedAmount : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP))
                .appliedCredits(charged ? appliedCredits : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP))
                .balanceDue(charged ? balanceDue : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP))
                .estimatedTotal(estimatedTotal)
                .hasCharge(charged)
                .hasPayment(paid)
                .chargeDate(chargeOpt.map(CustomerAccountEntryEntity::getEntryDate).orElse(null))
                .build());
    }

    private Set<Long> findExtendedSearchCustomerIds(String searchNorm) {
        if (searchNorm == null || searchNorm.isEmpty()) {
            return Set.of();
        }
        Set<Long> ids = new HashSet<>();
        ids.addAll(productionOrderRepository.findCustomerIdsByCodeOrVendorShipment(searchNorm));
        ids.addAll(productShipmentRepository.findCustomerIdsByShipmentNumber(searchNorm));
        ids.addAll(entryRepository.findCustomerIdsByDocumentReference(searchNorm));
        return ids;
    }

    private static boolean matchesReceivableRowSearch(
            CustomerEntity customer,
            ProductionOrderEntity order,
            ProductionOrderPartialReleaseEntity release,
            ProductShipmentEntity shipment,
            CustomerAccountEntryEntity charge,
            String searchNorm) {
        if (searchNorm == null || searchNorm.isEmpty()) {
            return true;
        }
        return contains(customer.getName(), searchNorm)
                || contains(customer.getLegacyCode(), searchNorm)
                || contains(customer.getNit(), searchNorm)
                || contains(customer.getPhone(), searchNorm)
                // Un envío directo de LF no tiene orden de producción: su cargo llega aquí sin orden.
                || (order != null && (
                        contains(order.getCode(), searchNorm)
                                || contains(order.getVendorShipmentNumber(), searchNorm)))
                || (release != null && contains(release.getLabel(), searchNorm))
                || (shipment != null && contains(shipment.getShipmentNumber(), searchNorm))
                || (charge != null && (
                        contains(charge.getInvoiceNumber(), searchNorm)
                                || contains(charge.getVendorShipmentNumber(), searchNorm)
                                || contains(charge.getDocumentNumber(), searchNorm)
                                || contains(charge.getReference(), searchNorm)));
    }

    private static boolean matchesChargeStatusFilter(
            String status,
            String statusFilter,
            Boolean hasCharge,
            Boolean hasPayment) {
        if (statusFilter != null && !statusFilter.equalsIgnoreCase(status)) {
            return false;
        }
        if (hasCharge != null) {
            boolean charged = !"NONE".equals(status);
            if (hasCharge != charged) {
                return false;
            }
        }
        if (hasPayment != null) {
            boolean paid = "PARTIAL".equals(status) || "PAID".equals(status);
            if (hasPayment != paid) {
                return false;
            }
        }
        return true;
    }

    private LfReceivableDocumentResponse toReceivableDocument(
            CustomerAccountEntryEntity charge,
            List<CustomerAccountEntryEntity> entries) {
        BigDecimal appliedCredits = computeAppliedCredits(charge, entries);
        BigDecimal balanceDue = computeChargeBalanceDue(charge, entries);
        String orderCode = resolveOrderCode(charge.getProductionOrderId());
        String partialLabel = resolvePartialReleaseLabel(charge.getPartialReleaseId());
        CustomerEntity customer = customerRepository.findById(charge.getCustomerId()).orElse(null);
        RouteMeta routeMeta = resolveRouteMeta(customer != null ? customer.getRouteLocationCode() : null);
        ProductionOrderEntity order = charge.getProductionOrderId() != null
                ? productionOrderRepository.findById(charge.getProductionOrderId()).orElse(null)
                : null;
        String orderKind = order != null ? resolveOrderKind(order) : charge.getOrderKind();
        List<ProductShipmentEntity> shipments = charge.getProductionOrderId() == null
                ? List.of()
                : productShipmentRepository.findByProductionOrderId(charge.getProductionOrderId());
        BigDecimal documentAmount = documentDebitTotal(charge, entries);
        return LfReceivableDocumentResponse.builder()
                .chargeEntryId(charge.getId())
                .customerId(charge.getCustomerId())
                .customerName(customer != null ? customer.getName() : null)
                .legacyCode(customer != null ? customer.getLegacyCode() : null)
                .nit(customer != null ? customer.getNit() : null)
                .routeLocationCode(customer != null ? customer.getRouteLocationCode() : null)
                .routeLocationLabel(routeMeta.label())
                .productionOrderId(charge.getProductionOrderId())
                .partialReleaseId(charge.getPartialReleaseId())
                .productShipmentId(charge.getProductShipmentId())
                .orderCode(orderCode)
                .orderKind(orderKind)
                .invoiceNumber(firstNonBlank(charge.getInvoiceNumber(), charge.getVendorShipmentNumber()))
                .documentNumber(firstNonBlank(charge.getDocumentNumber(), orderCode, charge.getVendorShipmentNumber()))
                .vendorShipmentNumber(charge.getVendorShipmentNumber())
                .partialReleaseLabel(partialLabel)
                .dueDate(chargeDueDate(charge, customer, shipments))
                .chargeDate(charge.getEntryDate())
                .chargeAmount(charge.getAmount())
                .documentAmount(documentAmount)
                .appliedCredits(appliedCredits)
                .balanceDue(balanceDue)
                .chargeStatus(resolveChargeStatus(Optional.of(charge), balanceDue, documentAmount))
                .build();
    }

    private LfSalesDocumentResponse toLfDocument(
            ProductionOrderEntity order,
            List<CustomerAccountEntryEntity> entries,
            boolean withBalance) {
        List<ProductionOrderItemEntity> orderItems =
                productionOrderItemRepository.findByProductionOrderId(order.getId());

        List<ProductionOrderPartialReleaseEntity> releases =
                partialReleaseRepository.findByProductionOrderIdOrderBySequenceNumAsc(order.getId());
        Set<Long> usedShipmentIds = new HashSet<>();
        List<LfPartialReleaseDocumentResponse> partialDocs = new ArrayList<>();
        List<ProductShipmentEntity> allShipments = productShipmentRepository.findByProductionOrderId(order.getId());
        LfChargeStates chargeStates = lfChargeStates(entries, order.getId(), allShipments);
        OrderChargeState orderCharge = chargeStates.forShipments(allShipments);
        for (ProductionOrderPartialReleaseEntity release : releases) {
            partialDocs.add(toPartialReleaseDoc(release, order, orderItems, chargeStates, withBalance));
            productShipmentRepository.findByPartialReleaseId(release.getId())
                    .forEach(s -> usedShipmentIds.add(s.getId()));
        }
        List<ProductShipmentEntity> looseShipments = allShipments.stream()
                .filter(s -> !usedShipmentIds.contains(s.getId()))
                .collect(Collectors.toList());
        if (!looseShipments.isEmpty()) {
            partialDocs.add(buildLooseShipmentsPartialDoc(order, orderItems, looseShipments, chargeStates, withBalance));
        }

        BigDecimal estimatedTotal = partialDocs.isEmpty()
                ? estimateLfOrderTotal(order)
                : partialDocs.stream()
                        .map(LfPartialReleaseDocumentResponse::getEstimatedTotal)
                        .filter(Objects::nonNull)
                        .reduce(BigDecimal.ZERO, BigDecimal::add)
                        .setScale(2, RoundingMode.HALF_UP);

        return LfSalesDocumentResponse.builder()
                .productionOrderId(order.getId())
                .orderCode(order.getCode())
                .orderKind(classifyOrderKind(order))
                .orderType(order.getOrderType())
                .vendorShipmentNumber(order.getVendorShipmentNumber())
                .status(order.getStatus())
                .startDate(order.getStartDate())
                .deliveryDate(order.getDeliveryDate())
                .estimatedTotal(estimatedTotal)
                .chargedAmount(withBalance ? orderCharge.documentTotal() : null)
                .balanceDue(withBalance ? orderCharge.balanceDue() : null)
                .chargeStatus(orderCharge.status())
                .chargeEntryId(orderCharge.charge().map(CustomerAccountEntryEntity::getId).orElse(null))
                .vendorShipmentVoided(order.getVendorShipmentVoidedAt() != null)
                .partialReleases(partialDocs)
                .build();
    }

    private LfPartialReleaseDocumentResponse toPartialReleaseDoc(
            ProductionOrderPartialReleaseEntity release,
            ProductionOrderEntity order,
            List<ProductionOrderItemEntity> orderItems,
            LfChargeStates chargeStates,
            boolean withBalance) {
        List<ProductShipmentEntity> shipments = productShipmentRepository.findByPartialReleaseId(release.getId());
        OrderChargeState orderCharge = chargeStates.forShipments(shipments);
        List<LfShipmentDocumentResponse> shipmentDocs = shipments.stream()
                .map(shipment -> toShipmentDoc(
                        shipment, order, orderItems, release.getId(), chargeStates.forShipment(shipment.getId()), withBalance))
                .collect(Collectors.toList());
        BigDecimal estimatedTotal = shipmentDocs.stream()
                .map(LfShipmentDocumentResponse::getEstimatedTotal)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);

        return LfPartialReleaseDocumentResponse.builder()
                .partialReleaseId(release.getId())
                .sequenceNum(release.getSequenceNum())
                .label(release.getLabel())
                .status(release.getStatus())
                .estimatedTotal(estimatedTotal.compareTo(BigDecimal.ZERO) > 0 ? estimatedTotal : null)
                .chargedAmount(withBalance ? orderCharge.documentTotal() : null)
                .balanceDue(withBalance ? orderCharge.balanceDue() : null)
                .chargeStatus(orderCharge.status())
                .chargeEntryId(orderCharge.charge().map(CustomerAccountEntryEntity::getId).orElse(null))
                .shipments(shipmentDocs)
                .build();
    }

    private LfPartialReleaseDocumentResponse buildLooseShipmentsPartialDoc(
            ProductionOrderEntity order,
            List<ProductionOrderItemEntity> orderItems,
            List<ProductShipmentEntity> shipments,
            LfChargeStates chargeStates,
            boolean withBalance) {
        OrderChargeState orderCharge = chargeStates.forShipments(shipments);
        List<LfShipmentDocumentResponse> shipmentDocs = shipments.stream()
                .map(shipment -> toShipmentDoc(
                        shipment,
                        order,
                        orderItems,
                        shipment.getPartialReleaseId(),
                        chargeStates.forShipment(shipment.getId()),
                        withBalance))
                .collect(Collectors.toList());
        BigDecimal estimatedTotal = shipmentDocs.stream()
                .map(LfShipmentDocumentResponse::getEstimatedTotal)
                .filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);
        return LfPartialReleaseDocumentResponse.builder()
                .partialReleaseId(null)
                .sequenceNum(null)
                .label(shipments.size() == 1 ? "Envío directo" : "Envíos directos")
                .status(null)
                .estimatedTotal(estimatedTotal.compareTo(BigDecimal.ZERO) > 0 ? estimatedTotal : null)
                .chargedAmount(withBalance ? orderCharge.documentTotal() : null)
                .balanceDue(withBalance ? orderCharge.balanceDue() : null)
                .chargeStatus(orderCharge.status())
                .chargeEntryId(orderCharge.charge().map(CustomerAccountEntryEntity::getId).orElse(null))
                .shipments(shipmentDocs)
                .build();
    }

    private LfShipmentDocumentResponse toShipmentDoc(
            ProductShipmentEntity shipment,
            ProductionOrderEntity order,
            List<ProductionOrderItemEntity> orderItems,
            Long partialReleaseId,
            OrderChargeState orderCharge,
            boolean withBalance) {
        ProductionOrderPartialReleaseEntity release = partialReleaseId != null
                ? partialReleaseRepository.findById(partialReleaseId).orElse(null)
                : null;
        BigDecimal estimatedTotal = estimateReceivableDocumentTotal(order, release, shipment);

        return LfShipmentDocumentResponse.builder()
                .productShipmentId(shipment.getId())
                .shipmentNumber(shipment.getShipmentNumber())
                .status(shipment.getStatus())
                .estimatedTotal(estimatedTotal)
                .chargedAmount(withBalance ? orderCharge.documentTotal() : null)
                .balanceDue(withBalance ? orderCharge.balanceDue() : null)
                .chargeStatus(orderCharge.status())
                .chargeEntryId(orderCharge.charge().map(CustomerAccountEntryEntity::getId).orElse(null))
                .build();
    }

    /**
     * Estado del cargo de cada envío de una orden (el suyo, o el cargo por orden completa anterior a este modelo) y el
     * de la orden sin envío. Un documento que agrupa envíos suma sus cargos distintos.
     */
    private record LfChargeStates(OrderChargeState orderLevel, Map<Long, OrderChargeState> byShipment) {

        OrderChargeState forShipment(Long shipmentId) {
            return byShipment.getOrDefault(shipmentId, orderLevel);
        }

        OrderChargeState forShipments(List<ProductShipmentEntity> shipments) {
            if (shipments == null || shipments.isEmpty()) {
                return orderLevel;
            }
            Map<Long, OrderChargeState> distinct = new LinkedHashMap<>();
            for (ProductShipmentEntity shipment : shipments) {
                OrderChargeState state = forShipment(shipment.getId());
                state.charge().ifPresent(charge -> distinct.putIfAbsent(charge.getId(), state));
            }
            if (distinct.isEmpty()) {
                return orderLevel;
            }
            if (distinct.size() == 1) {
                return distinct.values().iterator().next();
            }
            BigDecimal total = BigDecimal.ZERO;
            BigDecimal due = BigDecimal.ZERO;
            for (OrderChargeState state : distinct.values()) {
                total = total.add(state.documentTotal());
                due = due.add(state.balanceDue());
            }
            total = total.setScale(2, RoundingMode.HALF_UP);
            due = due.setScale(2, RoundingMode.HALF_UP);
            String status = due.compareTo(BigDecimal.ZERO) <= 0 ? "PAID"
                    : due.compareTo(total) < 0 ? "PARTIAL" : "CHARGED";
            return new OrderChargeState(Optional.empty(), total, due, status);
        }
    }

    private LfChargeStates lfChargeStates(
            List<CustomerAccountEntryEntity> entries, Long productionOrderId, List<ProductShipmentEntity> shipments) {
        Map<Long, OrderChargeState> byShipment = new HashMap<>();
        for (ProductShipmentEntity shipment : shipments) {
            byShipment.put(shipment.getId(), orderChargeState(entries, productionOrderId, shipment.getId()));
        }
        return new LfChargeStates(orderChargeState(entries, productionOrderId, null), byShipment);
    }

    private static String resolveChargeStatus(
            Optional<CustomerAccountEntryEntity> charge, BigDecimal balanceDue, BigDecimal documentTotal) {
        if (charge.isEmpty()) {
            return "NONE";
        }
        if (documentTotal != null && documentTotal.compareTo(BigDecimal.ZERO) <= 0) {
            // Cargo por orden completa recortado a cero: aún no se despachó nada, no hay nada que cobrar.
            return "NONE";
        }
        if (balanceDue == null || balanceDue.compareTo(BigDecimal.ZERO) <= 0) {
            return "PAID";
        }
        BigDecimal total = documentTotal != null ? documentTotal : charge.get().getAmount();
        if (total != null && balanceDue.compareTo(total) < 0) {
            return "PARTIAL";
        }
        return "CHARGED";
    }

    /** Estado del cargo de la orden. Lo usa también el catálogo OPV para no ofrecer otro cargo. */
    public String orderChargeStatus(List<CustomerAccountEntryEntity> entries, Long productionOrderId) {
        return orderChargeStatus(entries, productionOrderId, null);
    }

    /**
     * Estado del cargo de un envío: el suyo; si no tiene, el cargo por orden completa anterior a este modelo.
     * {@code entries} debe venir ya filtrado por {@link #visibleEntries} (solo lo despachado).
     */
    public String orderChargeStatus(
            List<CustomerAccountEntryEntity> entries, Long productionOrderId, Long productShipmentId) {
        return orderChargeState(entries == null ? List.of() : entries, productionOrderId, productShipmentId).status();
    }

    private Optional<CustomerAccountEntryEntity> findOrderCharge(
            List<CustomerAccountEntryEntity> entries, Long productionOrderId, Long productShipmentId) {
        if (entries == null || productionOrderId == null) {
            return Optional.empty();
        }
        List<CustomerAccountEntryEntity> charges = entries.stream()
                .filter(e -> TYPE_CHARGE.equalsIgnoreCase(e.getEntryType()))
                .filter(e -> STATUS_ACTIVE.equalsIgnoreCase(e.getStatus()))
                .filter(e -> productionOrderId.equals(e.getProductionOrderId()))
                .toList();
        Comparator<CustomerAccountEntryEntity> byId =
                Comparator.comparing(CustomerAccountEntryEntity::getId, Comparator.nullsLast(Long::compareTo));
        if (productShipmentId != null) {
            Optional<CustomerAccountEntryEntity> own = charges.stream()
                    .filter(e -> productShipmentId.equals(e.getProductShipmentId()))
                    .min(byId);
            if (own.isPresent()) {
                return own;
            }
        }
        return charges.stream().filter(e -> e.getProductShipmentId() == null).min(byId);
    }

    private OrderChargeState orderChargeState(List<CustomerAccountEntryEntity> entries, Long productionOrderId) {
        return orderChargeState(entries, productionOrderId, null);
    }

    private OrderChargeState orderChargeState(
            List<CustomerAccountEntryEntity> entries, Long productionOrderId, Long productShipmentId) {
        Optional<CustomerAccountEntryEntity> charge = findOrderCharge(entries, productionOrderId, productShipmentId);
        if (charge.isEmpty()) {
            BigDecimal zero = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
            return new OrderChargeState(Optional.empty(), zero, zero, "NONE");
        }
        BigDecimal total = documentDebitTotal(charge.get(), entries);
        BigDecimal due = computeChargeBalanceDue(charge.get(), entries);
        return new OrderChargeState(charge, total, due, resolveChargeStatus(charge, due, total));
    }

    private record OrderChargeState(
            Optional<CustomerAccountEntryEntity> charge,
            BigDecimal documentTotal,
            BigDecimal balanceDue,
            String status) {}

    private BigDecimal computeChargeBalanceDue(CustomerAccountEntryEntity charge) {
        // Tope de un abono: el mayor entre el cargo real (un cliente puede pagar por adelantado, aunque no se haya
        // despachado todo) y el visible (que suma el costo de envío de lo despachado).
        List<CustomerAccountEntryEntity> active = loadActiveEntries(charge.getCustomerId());
        BigDecimal real = computeChargeBalanceDue(charge, active);
        List<CustomerAccountEntryEntity> visible = visibleEntries(active);
        BigDecimal shown = visible.stream()
                .filter(e -> Objects.equals(e.getId(), charge.getId()))
                .findFirst()
                .map(effective -> computeChargeBalanceDue(effective, visible))
                .orElse(BigDecimal.ZERO);
        return real.max(shown).setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal computeAppliedCredits(CustomerAccountEntryEntity charge, List<CustomerAccountEntryEntity> entries) {
        if (charge == null || charge.getId() == null || entries == null) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        return entries.stream()
                .filter(e -> STATUS_ACTIVE.equalsIgnoreCase(e.getStatus()))
                .filter(e -> charge.getId().equals(e.getAppliedToEntryId()))
                .filter(e -> isCreditType(e.getEntryType()))
                .map(this::resolveAppliedCreditAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal documentDebitTotal(CustomerAccountEntryEntity charge, List<CustomerAccountEntryEntity> entries) {
        BigDecimal total = charge.getAmount() != null ? charge.getAmount() : BigDecimal.ZERO;
        if (charge.getId() != null && entries != null) {
            for (CustomerAccountEntryEntity entry : entries) {
                if (isActiveAdjustmentOf(charge, entry) && entry.getAmount() != null) {
                    total = total.add(entry.getAmount());
                }
            }
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }

    private static boolean isActiveAdjustmentOf(CustomerAccountEntryEntity charge, CustomerAccountEntryEntity entry) {
        return entry != null
                && charge.getId() != null
                && STATUS_ACTIVE.equalsIgnoreCase(entry.getStatus())
                && TYPE_CHARGE_ADJUSTMENT.equalsIgnoreCase(entry.getEntryType())
                && charge.getId().equals(entry.getAppliedToEntryId());
    }

    private BigDecimal computeChargeBalanceDue(CustomerAccountEntryEntity charge, List<CustomerAccountEntryEntity> entries) {
        BigDecimal applied = computeAppliedCredits(charge, entries);
        return documentDebitTotal(charge, entries).subtract(applied).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
    }

    private Map<Long, ChargeMeta> buildChargeMetaMap(List<CustomerAccountEntryEntity> entries) {
        Map<Long, ChargeMeta> map = new HashMap<>();
        for (CustomerAccountEntryEntity entry : entries) {
            if (TYPE_CHARGE.equalsIgnoreCase(entry.getEntryType())) {
                map.put(entry.getId(), new ChargeMeta(entry, computeChargeBalanceDue(entry, entries)));
            }
        }
        return map;
    }

    private record ChargeMeta(CustomerAccountEntryEntity charge, BigDecimal balanceDue) {}

    private void validateDocumentLinks(String entryType, CustomerAccountEntryRequest request, ProductionOrderEntity linkedOrder)
            throws BusinessException {
        if (request.getPartialReleaseId() != null) {
            ProductionOrderPartialReleaseEntity release = partialReleaseRepository.findById(request.getPartialReleaseId())
                    .orElseThrow(() -> new BusinessException("Liberación parcial no encontrada."));
            if (linkedOrder != null && !release.getProductionOrderId().equals(linkedOrder.getId())) {
                throw new BusinessException("La liberación parcial no pertenece a la orden indicada.");
            }
        }
        if (request.getProductShipmentId() != null) {
            ProductShipmentEntity shipment = productShipmentRepository.findById(request.getProductShipmentId())
                    .orElseThrow(() -> new BusinessException("Envío no encontrado."));
            if (linkedOrder != null && shipment.getProductionOrderId() != null
                    && !shipment.getProductionOrderId().equals(linkedOrder.getId())) {
                throw new BusinessException("El envío no pertenece a la orden indicada.");
            }
        }
        if (TYPE_RETURN.equals(entryType) && trimToNull(request.getReturnVoucherNumber()) == null) {
            throw new BusinessException("La boleta de devolución es obligatoria.");
        }
    }

    private ProductionOrderEntity resolveLinkedOrder(CustomerEntity customer, CustomerAccountEntryRequest request)
            throws ResourceNotFoundException, BusinessException {
        if (request.getProductionOrderId() == null) {
            return null;
        }
        ProductionOrderEntity linkedOrder = productionOrderRepository.findById(request.getProductionOrderId())
                .orElseThrow(() -> new ResourceNotFoundException("ProductionOrder", request.getProductionOrderId()));
        if (linkedOrder.getCustomerId() == null || !linkedOrder.getCustomerId().equals(customer.getId())) {
            throw new BusinessException("La orden de producción no pertenece a este cliente.");
        }
        if ("CANCELLED".equalsIgnoreCase(linkedOrder.getStatus())) {
            throw new BusinessException("No se puede vincular una orden cancelada.");
        }
        return linkedOrder;
    }

    private CustomerAccountEntryEntity resolveAppliedCharge(
            Long customerId,
            String entryType,
            CustomerAccountEntryRequest request) throws BusinessException {
        if (!isCreditType(entryType)) {
            return null;
        }
        Long appliedId = request.getAppliedToEntryId();
        if (appliedId == null) {
            throw new BusinessException("El pago, la nota de crédito o la devolución debe aplicarse al cargo de la orden.");
        }
        CustomerAccountEntryEntity charge = entryRepository.findById(appliedId)
                .orElseThrow(() -> new BusinessException("Cargo vinculado no encontrado."));
        if (!customerId.equals(charge.getCustomerId())) {
            throw new BusinessException("El cargo no pertenece a este cliente.");
        }
        if (!TYPE_CHARGE.equalsIgnoreCase(charge.getEntryType()) || !STATUS_ACTIVE.equalsIgnoreCase(charge.getStatus())) {
            throw new BusinessException("Solo se puede aplicar a un cargo activo.");
        }
        return charge;
    }

    private void validatePaymentFields(
            String entryType,
            String conceptCode,
            CustomerAccountEntryRequest request,
            CustomerAccountEntryEntity chargeTarget) throws BusinessException {
        if (!TYPE_PAYMENT.equals(entryType)) {
            return;
        }
        if (trimToNull(request.getReceiptNumber()) == null) {
            throw new BusinessException("El número de recibo es obligatorio.");
        }
        if (request.getCollectionDate() == null) {
            throw new BusinessException("La fecha de cobro (aplicación) es obligatoria.");
        }
        if (CONCEPT_DISCHARGE.equals(conceptCode) && chargeTarget == null) {
            throw new BusinessException("La descarga requiere un documento con saldo pendiente.");
        }
    }

    private BigDecimal resolveNetAmount(String entryType, CustomerAccountEntryRequest request) throws BusinessException {
        BigDecimal gross = request.getGrossCollectedAmount() != null
                ? request.getGrossCollectedAmount()
                : request.getAmount();
        if (gross == null || gross.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException("Ingrese un monto válido mayor a cero.");
        }
        gross = gross.setScale(2, RoundingMode.HALF_UP);

        BigDecimal discount = BigDecimal.ZERO;
        if (request.getPaymentDiscountAmount() != null && request.getPaymentDiscountAmount().compareTo(BigDecimal.ZERO) > 0) {
            discount = request.getPaymentDiscountAmount().setScale(2, RoundingMode.HALF_UP);
        } else if (request.getPaymentDiscountPercent() != null && request.getPaymentDiscountPercent().compareTo(BigDecimal.ZERO) > 0) {
            discount = gross.multiply(request.getPaymentDiscountPercent())
                    .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        }

        if (TYPE_PAYMENT.equals(entryType) || TYPE_RETURN.equals(entryType)) {
            BigDecimal net = gross.subtract(discount);
            if (net.compareTo(BigDecimal.ZERO) <= 0) {
                throw new BusinessException("El monto neto debe ser mayor a cero.");
            }
            request.setGrossCollectedAmount(gross);
            request.setPaymentDiscountAmount(discount.compareTo(BigDecimal.ZERO) > 0 ? discount : null);
            return net.setScale(2, RoundingMode.HALF_UP);
        }
        return request.getAmount().setScale(2, RoundingMode.HALF_UP);
    }

    private String resolvePaymentMethod(String entryType, String conceptCode, CustomerAccountEntryRequest request) {
        if (!TYPE_PAYMENT.equals(entryType)) {
            return null;
        }
        if (trimToNull(request.getPaymentMethod()) != null) {
            return trimToNull(request.getPaymentMethod());
        }
        if ("3".equals(conceptCode)) {
            return "CHEQUE";
        }
        if ("4".equals(conceptCode)) {
            return "EFECTIVO";
        }
        return null;
    }

    private String resolveVendorShipmentNumber(
            CustomerAccountEntryRequest request,
            ProductionOrderEntity linkedOrder,
            CustomerAccountEntryEntity chargeTarget) {
        if (trimToNull(request.getVendorShipmentNumber()) != null) {
            return trimToNull(request.getVendorShipmentNumber());
        }
        if (chargeTarget != null && trimToNull(chargeTarget.getVendorShipmentNumber()) != null) {
            return chargeTarget.getVendorShipmentNumber();
        }
        if (linkedOrder != null) {
            return linkedOrder.getVendorShipmentNumber();
        }
        if (request.getProductShipmentId() != null) {
            return productShipmentRepository.findById(request.getProductShipmentId())
                    .map(ProductShipmentEntity::getShipmentNumber)
                    .orElse(null);
        }
        return null;
    }

    private String resolvePartialReleaseLabel(Long partialReleaseId) {
        if (partialReleaseId == null) {
            return null;
        }
        return partialReleaseRepository.findById(partialReleaseId)
                .map(r -> r.getLabel() != null ? r.getLabel() : "Parcial #" + r.getSequenceNum())
                .orElse(null);
    }

    /**
     * Por cobrar de cada cartera (Fossiles / GCF) = suma de los documentos con saldo, uno por uno, igual que el
     * reporte impreso. Un documento es un cargo con sus ajustes de envío y lo que se le aplicó (pagos, notas,
     * devoluciones). Un documento saldado o a favor del cliente vale cero: no le resta a otro documento. Sin esto,
     * los abonos de un cargo que la cartera ya no muestra (su envío quedó sin despachar o anulado) se comían el
     * saldo de otro documento del mismo cliente y el total quedaba por debajo de lo listado.
     */
    private KindSplit computeKindSplit(List<CustomerAccountEntryEntity> entries) {
        Map<Long, String> kindByOrderId = new HashMap<>();
        Map<Long, BigDecimal> balanceByDocument = new LinkedHashMap<>();
        Map<Long, String> kindByDocument = new HashMap<>();
        for (CustomerAccountEntryEntity entry : entries) {
            if (!STATUS_ACTIVE.equalsIgnoreCase(entry.getStatus()) || entry.getId() == null) {
                continue;
            }
            String kind = resolveEntryOrderKind(entry, kindByOrderId);
            if (kind == null) {
                continue;
            }
            boolean debit = isDebitType(entry.getEntryType());
            boolean credit = isCreditType(entry.getEntryType());
            if (!debit && !credit) {
                continue;
            }
            if (credit && entry.getAppliedToEntryId() == null) {
                continue;
            }
            boolean ownDocument = debit && (entry.getAppliedToEntryId() == null
                    || !TYPE_CHARGE_ADJUSTMENT.equalsIgnoreCase(entry.getEntryType()));
            Long documentId = ownDocument ? entry.getId() : entry.getAppliedToEntryId();
            BigDecimal delta = debit
                    ? (entry.getAmount() != null ? entry.getAmount() : BigDecimal.ZERO)
                    : resolveAppliedCreditAmount(entry).negate();
            balanceByDocument.merge(documentId, delta, BigDecimal::add);
            // La cartera del documento la define su cargo; un abono o ajuste solo la pone si el cargo no está.
            if (ownDocument) {
                kindByDocument.put(documentId, kind);
            } else {
                kindByDocument.putIfAbsent(documentId, kind);
            }
        }
        BigDecimal opv = BigDecimal.ZERO;
        BigDecimal opc = BigDecimal.ZERO;
        for (Map.Entry<Long, BigDecimal> document : balanceByDocument.entrySet()) {
            if (document.getValue().compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            String kind = kindByDocument.get(document.getKey());
            if ("OPV".equalsIgnoreCase(kind)) {
                opv = opv.add(document.getValue());
            } else if ("OPC".equalsIgnoreCase(kind)) {
                opc = opc.add(document.getValue());
            }
        }
        return new KindSplit(opv.setScale(2, RoundingMode.HALF_UP), opc.setScale(2, RoundingMode.HALF_UP));
    }

    private String resolveEntryOrderKind(CustomerAccountEntryEntity entry, Map<Long, String> kindByOrderId) {
        if (entry.getProductionOrderId() != null) {
            return kindByOrderId.computeIfAbsent(entry.getProductionOrderId(), id ->
                    productionOrderRepository.findById(id)
                            .map(this::resolveOrderKind)
                            .orElse(entry.getOrderKind()));
        }
        return entry.getOrderKind();
    }

    private record KindSplit(BigDecimal opvDue, BigDecimal opcDue) {}

    private BigDecimal estimateLfOrderTotal(ProductionOrderEntity order) {
        List<ProductionOrderItemEntity> items = productionOrderItemRepository.findByProductionOrderId(order.getId());
        return estimateOrderItemsTotal(order, items);
    }

    private BigDecimal estimateReceivableDocumentTotal(
            ProductionOrderEntity order,
            ProductionOrderPartialReleaseEntity release,
            ProductShipmentEntity shipment) {
        if (shipment != null) {
            List<ProductionOrderItemEntity> orderItems =
                    productionOrderItemRepository.findByProductionOrderId(order.getId());
            return estimateShipmentDocumentTotal(order, orderItems, release, shipment);
        }
        if (release != null) {
            List<ProductShipmentEntity> shipments = productShipmentRepository.findByPartialReleaseId(release.getId());
            if (shipments.isEmpty()) {
                return null;
            }
            List<ProductionOrderItemEntity> orderItems =
                    productionOrderItemRepository.findByProductionOrderId(order.getId());
            BigDecimal total = BigDecimal.ZERO;
            for (ProductShipmentEntity s : shipments) {
                total = total.add(estimateShipmentDocumentTotal(order, orderItems, release, s));
            }
            return total.setScale(2, RoundingMode.HALF_UP);
        }
        List<ProductionOrderItemEntity> items = productionOrderItemRepository.findByProductionOrderId(order.getId());
        return estimateOrderItemsSubtotal(items, isLfReceivableOrder(order));
    }

    private BigDecimal estimateShipmentDocumentTotal(
            ProductionOrderEntity order,
            List<ProductionOrderItemEntity> orderItems,
            ProductionOrderPartialReleaseEntity release,
            ProductShipmentEntity shipment) {
        BigDecimal itemsSubtotal = estimateShipmentProductsSubtotal(order, orderItems, release, shipment);
        OrderMeta meta = parseOrderMeta(order.getObservations());
        BigDecimal packingSubtotal = BigDecimal.ZERO;
        BigDecimal shippingCost = actualShippingCost(shipment);
        if (shippingCost == null) {
            shippingCost = BigDecimal.ZERO;
        }
        if (includeFirstReleaseExtras(release)) {
            packingSubtotal = meta.packingItems.stream()
                    .map(p -> p.unitPrice.multiply(p.quantity))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
        }
        return itemsSubtotal.add(packingSubtotal).add(shippingCost).setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * Valor de los productos realmente en el envío (cantidad del envío × precio congelado), sin empaque ni
     * costo de envío. Es la base del cargo por despacho.
     */
    private BigDecimal estimateShipmentProductsSubtotal(
            ProductionOrderEntity order,
            List<ProductionOrderItemEntity> orderItems,
            ProductionOrderPartialReleaseEntity release,
            ProductShipmentEntity shipment) {
        return estimateShipmentProductsSubtotal(order, orderItems, release, shipment, true);
    }

    /**
     * @param wholeOrderFallback true: un envío sin líneas (o sin precio) se valora con toda la orden, como en los
     *                           estimados en pantalla. false: solo cuenta lo que el envío trae (cargo por despacho).
     */
    private BigDecimal estimateShipmentProductsSubtotal(
            ProductionOrderEntity order,
            List<ProductionOrderItemEntity> orderItems,
            ProductionOrderPartialReleaseEntity release,
            ProductShipmentEntity shipment,
            boolean wholeOrderFallback) {
        boolean preferSellerPrice = isLfReceivableOrder(order);
        Map<String, BigDecimal> unitPriceByKey = buildUnitPriceByProductColor(orderItems, preferSellerPrice);
        List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentId(shipment.getId());

        BigDecimal itemsSubtotal;
        if (details.isEmpty()) {
            Long releaseId = release != null ? release.getId() : shipment.getPartialReleaseId();
            if (releaseId != null) {
                itemsSubtotal = estimatePartialReleaseLinesSubtotal(releaseId, orderItems, preferSellerPrice);
            } else if (wholeOrderFallback) {
                itemsSubtotal = estimateOrderItemsSubtotal(orderItems, preferSellerPrice);
            } else {
                itemsSubtotal = BigDecimal.ZERO;
            }
        } else {
            itemsSubtotal = BigDecimal.ZERO;
            for (ProductShipmentDetailEntity detail : details) {
                BigDecimal unitPrice = resolveShipmentLineUnitPrice(
                        detail, unitPriceByKey, orderItems, preferSellerPrice);
                int qty = resolveShipmentDetailQuantity(detail);
                if (qty > 0) {
                    itemsSubtotal = itemsSubtotal.add(unitPrice.multiply(BigDecimal.valueOf(qty)));
                }
            }
            if (itemsSubtotal.compareTo(BigDecimal.ZERO) == 0) {
                Long releaseId = release != null ? release.getId() : shipment.getPartialReleaseId();
                if (releaseId != null) {
                    itemsSubtotal = estimatePartialReleaseLinesSubtotal(
                            releaseId, orderItems, preferSellerPrice);
                }
            }
            boolean partialDoc = release != null || shipment.getPartialReleaseId() != null;
            if (itemsSubtotal.compareTo(BigDecimal.ZERO) == 0 && !partialDoc && wholeOrderFallback) {
                itemsSubtotal = estimateOrderItemsSubtotal(orderItems, preferSellerPrice);
            }
        }

        return itemsSubtotal.setScale(2, RoundingMode.HALF_UP);
    }

    private int resolveShipmentDetailQuantity(ProductShipmentDetailEntity detail) {
        if (detail.getQuantity() == null) {
            return 0;
        }
        return detail.getQuantity().setScale(0, RoundingMode.HALF_UP).intValue();
    }

    private BigDecimal estimatePartialReleaseLinesSubtotal(
            Long releaseId,
            List<ProductionOrderItemEntity> orderItems,
            boolean preferSellerPrice) {
        Map<Long, ProductionOrderItemEntity> itemById = orderItems.stream()
                .collect(Collectors.toMap(ProductionOrderItemEntity::getId, i -> i, (a, b) -> a));
        List<ProductionOrderPartialReleaseLineEntity> releaseLines =
                partialReleaseLineRepository.findByReleaseId(releaseId);
        BigDecimal total = BigDecimal.ZERO;
        for (ProductionOrderPartialReleaseLineEntity line : releaseLines) {
            ProductionOrderItemEntity item = itemById.get(line.getProductionOrderItemId());
            if (item == null) {
                continue;
            }
            Map<String, BigDecimal> sizes = ProductInventorySizesJson.parse(line.getSizesData());
            if (!sizes.isEmpty()) {
                for (Map.Entry<String, BigDecimal> entry : sizes.entrySet()) {
                    if (entry.getValue() == null) {
                        continue;
                    }
                    int qty = entry.getValue().setScale(0, RoundingMode.HALF_UP).intValue();
                    if (qty <= 0) {
                        continue;
                    }
                    BigDecimal unitPrice = resolveUnitPriceForSize(item, entry.getKey(), preferSellerPrice);
                    total = total.add(unitPrice.multiply(BigDecimal.valueOf(qty)));
                }
            } else if (line.getQuantity() != null && line.getQuantity() > 0) {
                BigDecimal unitPrice = resolveUnitPrice(item, preferSellerPrice);
                total = total.add(unitPrice.multiply(BigDecimal.valueOf(line.getQuantity())));
            }
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal estimateOrderItemsSubtotal(
            List<ProductionOrderItemEntity> items, boolean preferSellerPrice) {
        BigDecimal itemsTotal = BigDecimal.ZERO;
        for (ProductionOrderItemEntity item : items) {
            itemsTotal = itemsTotal.add(ProductionOrderItemPricing.itemSubtotal(
                    item, productId -> productRepository.findById(productId)
                            .map(p -> resolveProductUnitPrice(p, preferSellerPrice))
                            .orElse(BigDecimal.ZERO)));
        }
        return itemsTotal.setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal estimateOrderItemsTotal(ProductionOrderEntity order, List<ProductionOrderItemEntity> items) {
        BigDecimal itemsTotal = estimateOrderItemsSubtotal(items, isLfReceivableOrder(order));
        OrderMeta meta = parseOrderMeta(order.getObservations());
        BigDecimal packingTotal = meta.packingItems.stream()
                .map(p -> p.unitPrice.multiply(p.quantity))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        return itemsTotal.add(packingTotal).add(meta.shippingCost).setScale(2, RoundingMode.HALF_UP);
    }

    private static boolean includeFirstReleaseExtras(ProductionOrderPartialReleaseEntity release) {
        return release == null || release.getSequenceNum() == null || release.getSequenceNum() == 1;
    }

    private Map<String, BigDecimal> buildUnitPriceByProductColor(
            List<ProductionOrderItemEntity> orderItems, boolean preferSellerPrice) {
        Map<String, BigDecimal> map = new HashMap<>();
        for (ProductionOrderItemEntity item : orderItems) {
            if (item.getProductId() == null) {
                continue;
            }
            String key = item.getProductId() + ":" + (item.getColorId() != null ? item.getColorId() : "");
            map.putIfAbsent(key, resolveUnitPrice(item, preferSellerPrice));
        }
        return map;
    }

    private BigDecimal resolveShipmentLineUnitPrice(
            ProductShipmentDetailEntity detail,
            Map<String, BigDecimal> unitPriceByKey,
            List<ProductionOrderItemEntity> orderItems,
            boolean preferSellerPrice) {
        // 1) Precio congelado en la línea del envío (lo que se usó al despachar; no catálogo actual).
        if (detail.getUnitPrice() != null && detail.getUnitPrice().compareTo(BigDecimal.ZERO) > 0) {
            return detail.getUnitPrice();
        }

        ProductionOrderItemEntity matched = findMatchingOrderItem(detail, orderItems);
        // 2) Precio guardado en la OP (unit_price / unit_prices_json), sin catálogo.
        if (matched != null) {
            BigDecimal opPrice = ProductionOrderItemPricing.resolveForSize(matched, detail.getSizeLabel(), null);
            if (opPrice.compareTo(BigDecimal.ZERO) > 0) {
                return opPrice;
            }
        }
        String key = detail.getProductId() + ":" + (detail.getColorId() != null ? detail.getColorId() : "");
        BigDecimal mapped = unitPriceByKey.get(key);
        if (mapped != null && mapped.compareTo(BigDecimal.ZERO) > 0) {
            return mapped;
        }
        for (ProductionOrderItemEntity item : orderItems) {
            if (detail.getProductId() != null && detail.getProductId().equals(item.getProductId())) {
                BigDecimal opPrice = ProductionOrderItemPricing.resolveForSize(item, detail.getSizeLabel(), null);
                if (opPrice.compareTo(BigDecimal.ZERO) > 0) {
                    return opPrice;
                }
            }
        }
        // 3) Último recurso: catálogo (solo envíos viejos sin precio congelado).
        if (matched != null) {
            BigDecimal sized = resolveUnitPriceForSize(matched, detail.getSizeLabel(), preferSellerPrice);
            if (sized.compareTo(BigDecimal.ZERO) > 0) {
                return sized;
            }
        }
        if (detail.getProductId() != null) {
            return productRepository.findById(detail.getProductId())
                    .map(p -> CinchoSizePricing.applySurcharge(
                            resolveProductUnitPrice(p, preferSellerPrice),
                            detail.getSizeLabel()))
                    .orElse(BigDecimal.ZERO);
        }
        return BigDecimal.ZERO;
    }

    private ProductionOrderItemEntity findMatchingOrderItem(
            ProductShipmentDetailEntity detail,
            List<ProductionOrderItemEntity> orderItems) {
        if (detail == null || detail.getProductId() == null || orderItems == null) {
            return null;
        }
        for (ProductionOrderItemEntity item : orderItems) {
            if (!detail.getProductId().equals(item.getProductId())) {
                continue;
            }
            if (detail.getColorId() == null && item.getColorId() == null) {
                return item;
            }
            if (detail.getColorId() != null && detail.getColorId().equals(item.getColorId())) {
                return item;
            }
        }
        return null;
    }

    /** Catálogo: precio vendedor solo en CxC Luis Felipe; OPCK/OPK usan precio de venta. */
    private BigDecimal resolveProductUnitPrice(ProductEntity product, boolean preferSellerPrice) {
        if (product == null) {
            return BigDecimal.ZERO;
        }
        if (preferSellerPrice
                && product.getSellerPrice() != null
                && product.getSellerPrice().compareTo(BigDecimal.ZERO) > 0) {
            return product.getSellerPrice();
        }
        if (product.getSalePrice() != null && product.getSalePrice().compareTo(BigDecimal.ZERO) > 0) {
            return product.getSalePrice();
        }
        if (product.getDiscountedPrice() != null && product.getDiscountedPrice().compareTo(BigDecimal.ZERO) > 0) {
            return product.getDiscountedPrice();
        }
        return BigDecimal.ZERO;
    }

    private BigDecimal resolveUnitPrice(ProductionOrderItemEntity item, boolean preferSellerPrice) {
        return resolveUnitPriceForSize(item, null, preferSellerPrice);
    }

    private BigDecimal resolveUnitPriceForSize(
            ProductionOrderItemEntity item, String sizeLabel, boolean preferSellerPrice) {
        return ProductionOrderItemPricing.resolveForSize(
                item,
                sizeLabel,
                productId -> productRepository.findById(productId)
                        .map(p -> resolveProductUnitPrice(p, preferSellerPrice))
                        .orElse(BigDecimal.ZERO));
    }

    private int resolveItemQuantity(ProductionOrderItemEntity item) {
        Map<String, BigDecimal> sizes = ProductInventorySizesJson.parse(item.getSizesData());
        if (!sizes.isEmpty()) {
            return sizes.values().stream()
                    .filter(Objects::nonNull)
                    .mapToInt(v -> v.intValue())
                    .sum();
        }
        return item.getQuantity() != null ? item.getQuantity() : 0;
    }

    private OrderMeta parseOrderMeta(String rawObservations) {
        String base = rawObservations != null ? rawObservations : "";
        String packingRaw = "";
        String shippingRaw = "";
        List<String> baseLines = new ArrayList<>();
        for (String line : base.split("\n")) {
            if (line.startsWith(OPV_PACKING_TAG)) {
                packingRaw = line.substring(OPV_PACKING_TAG.length()).trim();
            } else if (line.startsWith(OPV_SHIPPING_TAG)) {
                shippingRaw = line.substring(OPV_SHIPPING_TAG.length()).trim();
            } else {
                baseLines.add(line);
            }
        }
        List<PackingItem> packingItems = new ArrayList<>();
        if (!packingRaw.isEmpty()) {
            try {
                List<Map<String, Object>> parsed = objectMapper.readValue(packingRaw, new TypeReference<>() {});
                for (Map<String, Object> row : parsed) {
                    BigDecimal quantity = toBigDecimal(row.get("quantity"));
                    BigDecimal unitPrice = toBigDecimal(row.get("unitPrice"));
                    if (quantity.compareTo(BigDecimal.ZERO) > 0) {
                        packingItems.add(new PackingItem(quantity, unitPrice));
                    }
                }
            } catch (Exception ignored) {
                // ignore malformed packing JSON
            }
        }
        BigDecimal shippingCost = BigDecimal.ZERO;
        if (!shippingRaw.isEmpty()) {
            try {
                shippingCost = new BigDecimal(shippingRaw.trim());
            } catch (NumberFormatException ignored) {
                shippingCost = BigDecimal.ZERO;
            }
        }
        return new OrderMeta(String.join("\n", baseLines).trim(), shippingCost, packingItems);
    }

    private static BigDecimal toBigDecimal(Object value) {
        if (value == null) {
            return BigDecimal.ZERO;
        }
        if (value instanceof BigDecimal bd) {
            return bd;
        }
        if (value instanceof Number n) {
            return BigDecimal.valueOf(n.doubleValue());
        }
        try {
            return new BigDecimal(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return BigDecimal.ZERO;
        }
    }

    private CustomerEntity loadCustomer(Long customerId) throws ResourceNotFoundException {
        return customerRepository.findById(customerId)
                .orElseThrow(() -> new ResourceNotFoundException("Customer", customerId));
    }

    private List<CustomerAccountEntryEntity> loadActiveEntries(Long customerId) {
        return entryRepository.findByCustomerIdAndStatusOrderByEntryDateAscIdAsc(customerId, STATUS_ACTIVE);
    }

    /** Movimientos activos del cliente tal como se deben ver y sumar (solo lo despachado). Solo para lectura. */
    private List<CustomerAccountEntryEntity> loadVisibleEntries(Long customerId) {
        return visibleEntries(loadActiveEntries(customerId));
    }

    /**
     * Cartera visible: solo cuenta lo despachado (envío SENT o DELIVERED). Devuelve la lista para leer y sumar, nunca
     * para guardar: lo que cambia son copias; el libro no se toca.
     * <ul>
     *   <li>Un cargo o ajuste ligado a un envío no despachado (borrador, confirmado, cancelado) no aparece.</li>
     *   <li>Un cargo por orden completa (modelo anterior, sin envío) de una orden que ya tiene envíos se recorta a
     *       lo despachado de esa orden: lo que aún no salió no se debe. Una orden sin ningún envío registrado
     *       (anterior a "Preparar envíos") no se recorta. El recorte nunca baja de lo que el cargo ya tiene aplicado en pagos, notas
     *       de crédito y devoluciones (menos sus ajustes de envío): recortar no crea crédito a favor.</li>
     *   <li>Ese cargo por orden completa solo trae productos: el costo de envío de cada envío despachado que no
     *       tiene su ajuste de envío se suma al cargo visible (si ya hay ajuste no se cuenta dos veces).</li>
     *   <li>Los movimientos anulados y los demás tipos (pagos, notas, saldo inicial) pasan sin cambio.</li>
     * </ul>
     */
    public List<CustomerAccountEntryEntity> visibleEntries(List<CustomerAccountEntryEntity> entries) {
        if (entries == null || entries.isEmpty()) {
            return entries == null ? List.of() : entries;
        }
        Map<Long, Optional<ProductShipmentEntity>> shipmentCache = new HashMap<>();
        Map<Long, Optional<DispatchedOrder>> capByOrder = new HashMap<>();
        Map<Integer, BigDecimal> clippedAt = new LinkedHashMap<>();
        Set<Long> adjustedShipmentIds = entries.stream()
                .filter(e -> TYPE_CHARGE_ADJUSTMENT.equalsIgnoreCase(e.getEntryType()))
                .filter(e -> STATUS_ACTIVE.equalsIgnoreCase(e.getStatus()))
                .map(CustomerAccountEntryEntity::getProductShipmentId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        List<CustomerAccountEntryEntity> visible = new ArrayList<>(entries.size());
        for (CustomerAccountEntryEntity entry : entries) {
            boolean charge = TYPE_CHARGE.equalsIgnoreCase(entry.getEntryType());
            boolean adjustment = TYPE_CHARGE_ADJUSTMENT.equalsIgnoreCase(entry.getEntryType());
            if (!STATUS_ACTIVE.equalsIgnoreCase(entry.getStatus()) || (!charge && !adjustment)) {
                visible.add(entry);
                continue;
            }
            if (entry.getProductShipmentId() != null) {
                Optional<ProductShipmentEntity> shipment = shipmentCache.computeIfAbsent(
                        entry.getProductShipmentId(), productShipmentRepository::findById);
                if (shipment.isPresent() && isDispatched(shipment.get())) {
                    visible.add(entry);
                }
                continue;
            }
            if (charge && entry.getProductionOrderId() != null && entry.getAmount() != null) {
                Optional<DispatchedOrder> dispatched = capByOrder.computeIfAbsent(
                        entry.getProductionOrderId(), id -> Optional.ofNullable(dispatchedOrder(id)));
                if (dispatched.isPresent()) {
                    BigDecimal shippingWithoutAdjustment = dispatched.get().shippingByShipment().entrySet().stream()
                            .filter(shipping -> !adjustedShipmentIds.contains(shipping.getKey()))
                            .map(Map.Entry::getValue)
                            .reduce(BigDecimal.ZERO, BigDecimal::add);
                    BigDecimal productsShown = dispatched.get().products() == null
                            ? entry.getAmount()
                            : dispatched.get().products().min(entry.getAmount());
                    BigDecimal visibleAmount = productsShown
                            .add(shippingWithoutAdjustment)
                            .setScale(2, RoundingMode.HALF_UP);
                    if (visibleAmount.compareTo(entry.getAmount()) != 0) {
                        clippedAt.put(visible.size(), visibleAmount);
                    }
                }
            }
            visible.add(entry);
        }
        if (clippedAt.isEmpty()) {
            return visible;
        }
        // Lo ya pagado es piso del recorte: sin esto, un cargo pagado por adelantado quedaría en crédito a favor.
        Map<Long, BigDecimal> creditsByCharge = new HashMap<>();
        Map<Long, BigDecimal> adjustmentsByCharge = new HashMap<>();
        for (CustomerAccountEntryEntity entry : visible) {
            if (!STATUS_ACTIVE.equalsIgnoreCase(entry.getStatus()) || entry.getAppliedToEntryId() == null) {
                continue;
            }
            if (isCreditType(entry.getEntryType())) {
                creditsByCharge.merge(entry.getAppliedToEntryId(), resolveAppliedCreditAmount(entry), BigDecimal::add);
            } else if (TYPE_CHARGE_ADJUSTMENT.equalsIgnoreCase(entry.getEntryType())) {
                adjustmentsByCharge.merge(entry.getAppliedToEntryId(), nz(entry.getAmount()), BigDecimal::add);
            }
        }
        for (Map.Entry<Integer, BigDecimal> clipped : clippedAt.entrySet()) {
            CustomerAccountEntryEntity original = visible.get(clipped.getKey());
            BigDecimal paidFloor = creditsByCharge.getOrDefault(original.getId(), BigDecimal.ZERO)
                    .subtract(adjustmentsByCharge.getOrDefault(original.getId(), BigDecimal.ZERO));
            BigDecimal target = clipped.getValue().max(paidFloor).setScale(2, RoundingMode.HALF_UP);
            if (target.compareTo(original.getAmount()) == 0) {
                continue;
            }
            CustomerAccountEntryEntity copy = new CustomerAccountEntryEntity();
            BeanUtils.copyProperties(original, copy);
            copy.setAmount(target);
            visible.set(clipped.getKey(), copy);
        }
        return visible;
    }

    /**
     * Lo despachado de una orden: valor de sus productos (null = salió toda la orden, el cargo no se recorta) y el
     * costo de envío de cada envío despachado.
     */
    private record DispatchedOrder(BigDecimal products, Map<Long, BigDecimal> shippingByShipment) {}

    /**
     * Lo despachado de la orden (productos null = no se recorta el cargo). Null si la orden no existe o si nunca entró al flujo de envíos: una
     * orden sin ninguna fila en product_shipment es anterior a "Preparar envíos" y no hay dato para saber si salió,
     * así que su cargo se deja completo.
     */
    private DispatchedOrder dispatchedOrder(Long productionOrderId) {
        ProductionOrderEntity order = productionOrderRepository.findById(productionOrderId).orElse(null);
        if (order == null) {
            return null;
        }
        List<ProductShipmentEntity> orderShipments = productShipmentRepository.findByProductionOrderId(productionOrderId);
        if (orderShipments.isEmpty()) {
            return null;
        }
        // Un envío histórico despachado dice que salió TODA la orden: el cargo no se recorta. Si el envío trae costo
        // de envío y no tiene ajuste, ese costo sí se suma (el cargo viejo solo trae productos).
        if (orderShipments.stream().anyMatch(s -> isDispatched(s) && isHistoricalShipment(s))) {
            Map<Long, BigDecimal> historicalShipping = new LinkedHashMap<>();
            for (ProductShipmentEntity shipment : orderShipments) {
                BigDecimal shipping = isDispatched(shipment) ? actualShippingCost(shipment) : null;
                if (shipping != null) {
                    historicalShipping.put(shipment.getId(), shipping);
                }
            }
            return new DispatchedOrder(null, historicalShipping);
        }
        List<ProductionOrderItemEntity> items = productionOrderItemRepository.findByProductionOrderId(productionOrderId);
        BigDecimal total = BigDecimal.ZERO;
        Map<Long, BigDecimal> shippingByShipment = new LinkedHashMap<>();
        boolean anyDispatched = false;
        for (ProductShipmentEntity shipment : orderShipments) {
            if (!isDispatched(shipment)) {
                continue;
            }
            anyDispatched = true;
            ProductionOrderPartialReleaseEntity release = shipment.getPartialReleaseId() == null
                    ? null
                    : partialReleaseRepository.findById(shipment.getPartialReleaseId()).orElse(null);
            BigDecimal shipmentProducts = estimateShipmentProductsSubtotal(order, items, release, shipment, false);
            if (shipmentProducts.signum() <= 0 && carriesWholeOrder(shipment)) {
                shipmentProducts = estimateOrderItemsSubtotal(items, isLfReceivableOrder(order));
            }
            total = total.add(shipmentProducts);
            BigDecimal shipping = actualShippingCost(shipment);
            if (shipping != null) {
                shippingByShipment.put(shipment.getId(), shipping);
            }
        }
        BigDecimal products = total.setScale(2, RoundingMode.HALF_UP);
        // Si lo despachado no se puede valorar (envíos sin precio en sus líneas y orden sin ítems), no hay base para
        // recortar: el cargo se deja completo y solo se le suma el costo de envío.
        return new DispatchedOrder(anyDispatched && products.signum() <= 0 ? null : products, shippingByShipment);
    }

    private BigDecimal computeBalance(List<CustomerAccountEntryEntity> entries) {
        BigDecimal balance = BigDecimal.ZERO;
        for (CustomerAccountEntryEntity entry : entries) {
            if (!STATUS_ACTIVE.equalsIgnoreCase(entry.getStatus())) {
                continue;
            }
            if (isDebitType(entry.getEntryType())) {
                balance = balance.add(entry.getAmount());
            } else if (isCreditType(entry.getEntryType())) {
                balance = balance.subtract(resolveAppliedCreditAmount(entry));
            }
        }
        return balance.setScale(2, RoundingMode.HALF_UP);
    }

    private static AccountSplit splitBalance(BigDecimal netBalance) {
        BigDecimal net = netBalance != null ? netBalance : BigDecimal.ZERO;
        BigDecimal due = net.compareTo(BigDecimal.ZERO) > 0 ? net.setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        BigDecimal credit = net.compareTo(BigDecimal.ZERO) < 0
                ? net.abs().setScale(2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;
        return new AccountSplit(due, credit);
    }

    private record AccountSplit(BigDecimal due, BigDecimal credit) {}

    @Transactional(readOnly = true)
    public boolean isLfVendorOrder(ProductionOrderEntity order) {
        return isLfReceivableOrder(order);
    }

    /** Clasificación OPV/OPC viva de una orden (misma regla del saldo por cartera). */
    public String resolveReceivableOrderKind(ProductionOrderEntity order) {
        return resolveOrderKind(order);
    }

    /** Monto bruto que el movimiento descuenta del saldo (incluye descuento al cobrar). */
    public BigDecimal resolveEntryAppliedCredit(CustomerAccountEntryEntity entry) {
        return resolveAppliedCreditAmount(entry);
    }

    @Transactional(readOnly = true)
    public BigDecimal estimateVendorOrderTotal(ProductionOrderEntity order) {
        return estimateLfOrderTotal(order);
    }

    /**
     * Total estimado de órdenes vendedor en lote, con el mismo cálculo de {@link #estimateVendorOrderTotal}
     * pero sin consultar la base de datos: ítems y catálogo llegan precargados.
     *
     * @param items        ítems de todas las órdenes (se agrupan por productionOrderId)
     * @param productsById catálogo de los productos de los ítems; los ausentes se valoran en cero
     * @return desglose por id de orden
     */
    public Map<Long, VendorOrderBreakdown> estimateVendorOrderBreakdowns(
            Collection<ProductionOrderEntity> orders,
            Collection<ProductionOrderItemEntity> items,
            Map<Long, ProductEntity> productsById) {
        Map<Long, List<ProductionOrderItemEntity>> itemsByOrderId = items.stream()
                .filter(i -> i.getProductionOrderId() != null)
                .collect(Collectors.groupingBy(ProductionOrderItemEntity::getProductionOrderId));
        Map<Long, ProductEntity> catalog = productsById != null ? productsById : Map.of();
        Map<Long, VendorOrderBreakdown> result = new LinkedHashMap<>();
        for (ProductionOrderEntity order : orders) {
            boolean preferSellerPrice = isLfReceivableOrder(order);
            java.util.function.Function<Long, BigDecimal> catalogPrice =
                    productId -> resolveProductUnitPrice(catalog.get(productId), preferSellerPrice);

            Map<Long, BigDecimal> subtotalByItemId = new LinkedHashMap<>();
            BigDecimal itemsTotal = BigDecimal.ZERO;
            for (ProductionOrderItemEntity item : itemsByOrderId.getOrDefault(order.getId(), List.of())) {
                BigDecimal subtotal = ProductionOrderItemPricing.itemSubtotal(item, catalogPrice);
                subtotalByItemId.put(item.getId(), subtotal);
                itemsTotal = itemsTotal.add(subtotal);
            }
            itemsTotal = itemsTotal.setScale(2, RoundingMode.HALF_UP);

            OrderMeta meta = parseOrderMeta(order.getObservations());
            BigDecimal packingTotal = meta.packingItems.stream()
                    .map(p -> p.unitPrice.multiply(p.quantity))
                    .reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal total = itemsTotal.add(packingTotal).add(meta.shippingCost).setScale(2, RoundingMode.HALF_UP);
            result.put(order.getId(), new VendorOrderBreakdown(
                    itemsTotal, subtotalByItemId, packingTotal, meta.shippingCost, total));
        }
        return result;
    }

    /**
     * @param itemsSubtotal     suma de subtotales de ítems (escala 2)
     * @param subtotalByItemId  subtotal de cada ítem, por id de ítem
     * @param packingTotal      empaque declarado en observaciones (__OPV_PACKING__)
     * @param shippingCost      envío declarado en observaciones (__OPV_SHIPPING__)
     * @param total             itemsSubtotal + packingTotal + shippingCost, escala 2
     */
    public record VendorOrderBreakdown(
            BigDecimal itemsSubtotal,
            Map<Long, BigDecimal> subtotalByItemId,
            BigDecimal packingTotal,
            BigDecimal shippingCost,
            BigDecimal total) {
    }

    /**
     * Movimiento activo de la cartera de un cliente de Luis Felipe, tal como lo muestra Cuentas por cobrar
     * ({@link #visibleEntries}: cargos de envíos no despachados fuera, cargos por orden completa recortados a lo
     * despachado).
     *
     * @param kind       OPV u OPC; null si el movimiento no es de esas carteras (cuenta solo para el saldo total)
     * @param documentId documento al que pertenece: el propio cargo, o el cargo al que se aplica un abono/ajuste;
     *                   null para un abono sin documento
     */
    public record LfLedgerEntry(CustomerAccountEntryEntity entry, String kind, Long documentId) {
    }

    /**
     * Producto que salió en un cargo por despacho, valorizado con el mismo precio del cargo.
     *
     * @param brandName marca de la línea de la OP (OPC de marcas sin producto de catálogo)
     */
    public record DispatchedProductLine(Long productId, String brandName, BigDecimal quantity, BigDecimal amount) {
    }

    /**
     * Cartera completa de los clientes de Luis Felipe para el dashboard de ventas: mismos clientes y mismos
     * movimientos visibles que «Cuentas por cobrar LF», en una sola consulta de movimientos.
     */
    @Transactional(readOnly = true)
    public List<LfLedgerEntry> loadLfLedger() {
        Set<Long> customerIds = new LinkedHashSet<>(entryRepository.findLuisFelipeReceivableCustomerIds());
        customerIds.addAll(entryRepository.findCustomerIdsWithLfOrderKindEntries());
        customerIds.remove(null);
        if (customerIds.isEmpty()) {
            return List.of();
        }
        List<CustomerAccountEntryEntity> visible =
                visibleEntries(entryRepository.findByCustomerIdInAndStatus(customerIds, STATUS_ACTIVE));
        Map<Long, String> kindByOrderId = new HashMap<>();
        Map<Long, String> kindByDocument = new HashMap<>();
        List<CustomerAccountEntryEntity> kept = new ArrayList<>();
        List<String> ownKinds = new ArrayList<>();
        List<Long> documents = new ArrayList<>();
        for (CustomerAccountEntryEntity entry : visible) {
            if (entry.getId() == null || !STATUS_ACTIVE.equalsIgnoreCase(entry.getStatus())) {
                continue;
            }
            boolean debit = isDebitType(entry.getEntryType());
            if (!debit && !isCreditType(entry.getEntryType())) {
                continue;
            }
            String kind = normalizeLfKind(resolveEntryOrderKind(entry, kindByOrderId));
            // Igual que el saldo por cartera: un ajuste aplicado a un cargo es parte de ese documento.
            boolean ownDocument = debit && (entry.getAppliedToEntryId() == null
                    || !TYPE_CHARGE_ADJUSTMENT.equalsIgnoreCase(entry.getEntryType()));
            Long documentId = ownDocument ? entry.getId() : entry.getAppliedToEntryId();
            if (ownDocument && kind != null) {
                kindByDocument.put(documentId, kind);
            }
            kept.add(entry);
            ownKinds.add(kind);
            documents.add(documentId);
        }
        List<LfLedgerEntry> rows = new ArrayList<>(kept.size());
        for (int i = 0; i < kept.size(); i++) {
            Long documentId = documents.get(i);
            // La cartera del documento la define su cargo; el abono o ajuste solo la pone si el cargo no la tiene.
            String kind = documentId != null && kindByDocument.containsKey(documentId)
                    ? kindByDocument.get(documentId)
                    : ownKinds.get(i);
            rows.add(new LfLedgerEntry(kept.get(i), kind, documentId));
        }
        return rows;
    }

    private static String normalizeLfKind(String kind) {
        if (kind == null) {
            return null;
        }
        String normalized = kind.trim().toUpperCase(Locale.ROOT);
        return "OPV".equals(normalized) || "OPC".equals(normalized) ? normalized : null;
    }

    /**
     * Productos que salieron en un cargo por despacho, con el mismo precio que usa el cargo: líneas del envío
     * (precio congelado, o el de la OP), o líneas del parcial, o la orden completa cuando el envío es histórico,
     * es el documento de toda la orden o el cargo es del modelo anterior (por orden, sin envío).
     * Un envío solo de empaques no trae productos.
     */
    @Transactional(readOnly = true)
    public List<DispatchedProductLine> dispatchedProductLines(CustomerAccountEntryEntity charge) {
        if (charge == null || !TYPE_CHARGE.equalsIgnoreCase(charge.getEntryType())) {
            return List.of();
        }
        ProductShipmentEntity shipment = charge.getProductShipmentId() != null
                ? productShipmentRepository.findById(charge.getProductShipmentId()).orElse(null)
                : null;
        Long orderId = charge.getProductionOrderId() != null
                ? charge.getProductionOrderId()
                : (shipment != null ? shipment.getProductionOrderId() : null);
        ProductionOrderEntity order = orderId != null ? productionOrderRepository.findById(orderId).orElse(null) : null;
        List<ProductionOrderItemEntity> items = orderId != null
                ? productionOrderItemRepository.findByProductionOrderId(orderId)
                : List.of();
        boolean preferSellerPrice = order == null || isLfReceivableOrder(order);

        if (shipment != null) {
            List<ProductShipmentDetailEntity> details = shipmentDetailRepository.findByShipmentId(shipment.getId());
            if (!details.isEmpty()) {
                Map<String, BigDecimal> unitPriceByKey = buildUnitPriceByProductColor(items, preferSellerPrice);
                List<DispatchedProductLine> lines = new ArrayList<>();
                for (ProductShipmentDetailEntity detail : details) {
                    int qty = resolveShipmentDetailQuantity(detail);
                    if (qty <= 0) {
                        continue;
                    }
                    BigDecimal unitPrice = resolveShipmentLineUnitPrice(detail, unitPriceByKey, items, preferSellerPrice);
                    ProductionOrderItemEntity matched = findMatchingOrderItem(detail, items);
                    lines.add(new DispatchedProductLine(
                            detail.getProductId(),
                            matched != null ? matched.getBrandName() : null,
                            BigDecimal.valueOf(qty),
                            unitPrice.multiply(BigDecimal.valueOf(qty)).setScale(2, RoundingMode.HALF_UP)));
                }
                return lines;
            }
            if (shipment.getPartialReleaseId() != null) {
                return partialReleaseProductLines(shipment.getPartialReleaseId(), items, preferSellerPrice);
            }
            if (!isHistoricalShipment(shipment) && !carriesWholeOrder(shipment)) {
                return List.of();
            }
        } else if (charge.getPartialReleaseId() != null) {
            return partialReleaseProductLines(charge.getPartialReleaseId(), items, preferSellerPrice);
        }
        List<DispatchedProductLine> lines = new ArrayList<>();
        for (ProductionOrderItemEntity item : items) {
            int qty = resolveItemQuantity(item);
            if (qty <= 0) {
                continue;
            }
            BigDecimal amount = ProductionOrderItemPricing.itemSubtotal(item, productId -> productRepository.findById(productId)
                    .map(p -> resolveProductUnitPrice(p, preferSellerPrice))
                    .orElse(BigDecimal.ZERO));
            lines.add(new DispatchedProductLine(item.getProductId(), item.getBrandName(),
                    BigDecimal.valueOf(qty), amount.setScale(2, RoundingMode.HALF_UP)));
        }
        return lines;
    }

    private List<DispatchedProductLine> partialReleaseProductLines(
            Long releaseId, List<ProductionOrderItemEntity> orderItems, boolean preferSellerPrice) {
        Map<Long, ProductionOrderItemEntity> itemById = orderItems.stream()
                .collect(Collectors.toMap(ProductionOrderItemEntity::getId, i -> i, (a, b) -> a));
        List<DispatchedProductLine> lines = new ArrayList<>();
        for (ProductionOrderPartialReleaseLineEntity line : partialReleaseLineRepository.findByReleaseId(releaseId)) {
            ProductionOrderItemEntity item = itemById.get(line.getProductionOrderItemId());
            if (item == null) {
                continue;
            }
            int qty = 0;
            BigDecimal amount = BigDecimal.ZERO;
            Map<String, BigDecimal> sizes = ProductInventorySizesJson.parse(line.getSizesData());
            if (!sizes.isEmpty()) {
                for (Map.Entry<String, BigDecimal> size : sizes.entrySet()) {
                    int sizeQty = size.getValue() != null
                            ? size.getValue().setScale(0, RoundingMode.HALF_UP).intValue()
                            : 0;
                    if (sizeQty <= 0) {
                        continue;
                    }
                    qty += sizeQty;
                    amount = amount.add(resolveUnitPriceForSize(item, size.getKey(), preferSellerPrice)
                            .multiply(BigDecimal.valueOf(sizeQty)));
                }
            } else if (line.getQuantity() != null && line.getQuantity() > 0) {
                qty = line.getQuantity();
                amount = resolveUnitPrice(item, preferSellerPrice).multiply(BigDecimal.valueOf(qty));
            }
            if (qty > 0) {
                lines.add(new DispatchedProductLine(item.getProductId(), item.getBrandName(),
                        BigDecimal.valueOf(qty), amount.setScale(2, RoundingMode.HALF_UP)));
            }
        }
        return lines;
    }

    private boolean isLfReceivableOrder(ProductionOrderEntity order) {
        if (order == null || order.getSellerName() == null) {
            return false;
        }
        if (!order.getSellerName().toUpperCase(Locale.ROOT).contains("LUIS FELIPE")) {
            return false;
        }
        String type = order.getOrderType() != null ? order.getOrderType().trim().toUpperCase(Locale.ROOT) : "";
        return !"INTERNA".equals(type) && !"CLIENTE_KIOSKO".equals(type);
    }

    private String resolveOrderKind(ProductionOrderEntity order) {
        if (order == null) {
            return null;
        }
        if (isLfReceivableOrder(order)) {
            return classifyOrderKind(order);
        }
        String type = order.getOrderType();
        if (type == null || type.isBlank()) {
            return "OP";
        }
        return type.trim().toUpperCase(Locale.ROOT);
    }

    private String classifyOrderKind(ProductionOrderEntity order) {
        String type = order.getOrderType() != null ? order.getOrderType().trim().toUpperCase(Locale.ROOT) : "";
        // GCF (OPC): cinchos y OPV de marcas (artículos con brandName / tipo MARCAS).
        // Fossiles (OPV): resto de órdenes de venta LF.
        if (isCinchoOrderType(type) || isMarcasOrderType(type)) {
            return "OPC";
        }
        return "OPV";
    }

    private static boolean isCinchoOrderType(String orderType) {
        return "CINCHOS".equals(orderType)
                || "CINCHOS_FOSSILES".equals(orderType)
                || "CINCHOS_MARCAS".equals(orderType);
    }

    private static boolean isMarcasOrderType(String orderType) {
        return "MARCAS".equals(orderType);
    }

    @Transactional(readOnly = true)
    public OrderChargeQuoteResponse quoteOrderCharge(Long productionOrderId) throws ResourceNotFoundException {
        ProductionOrderEntity order = productionOrderRepository.findById(productionOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("ProductionOrder", productionOrderId));
        OrderChargeAmounts quote = computeOrderChargeAmounts(order);
        return OrderChargeQuoteResponse.builder()
                .productionOrderId(order.getId())
                .orderCode(order.getCode())
                .orderKind(resolveOrderKind(order))
                .productsTotal(quote.products())
                .shippingTotal(quote.shipping())
                .amount(quote.products())
                .orderTotal(quote.orderTotal())
                .shippingLines(quote.lines())
                .build();
    }

    private OrderChargeAmounts computeOrderChargeAmounts(ProductionOrderEntity order) {
        List<ProductionOrderItemEntity> items = productionOrderItemRepository.findByProductionOrderId(order.getId());
        BigDecimal products = estimateOrderItemsSubtotal(items, isLfReceivableOrder(order));
        List<OrderChargeShippingLineResponse> lines = new ArrayList<>();
        BigDecimal shipping = BigDecimal.ZERO;
        for (ProductShipmentEntity shipment : productShipmentRepository.findByProductionOrderId(order.getId())) {
            BigDecimal cost = actualShippingCost(shipment);
            if (cost == null) {
                continue;
            }
            lines.add(OrderChargeShippingLineResponse.builder()
                    .partialReleaseId(shipment.getPartialReleaseId())
                    .productShipmentId(shipment.getId())
                    .shipmentNumber(shipment.getShipmentNumber())
                    .shippingCost(cost)
                    .build());
            shipping = shipping.add(cost);
        }
        shipping = shipping.setScale(2, RoundingMode.HALF_UP);
        return new OrderChargeAmounts(products, shipping, products.add(shipping).setScale(2, RoundingMode.HALF_UP), lines);
    }

    /** Costo real del envío. Null si no hay costo o no es positivo: no se estima. */
    private static BigDecimal actualShippingCost(ProductShipmentEntity shipment) {
        if (shipment == null || shipment.getShippingCost() == null
                || shipment.getShippingCost().compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }
        return shipment.getShippingCost().setScale(2, RoundingMode.HALF_UP);
    }

    private record OrderChargeAmounts(
            BigDecimal products, BigDecimal shipping, BigDecimal orderTotal, List<OrderChargeShippingLineResponse> lines) {}

    private CustomerEntity lockCustomer(Long customerId) throws ResourceNotFoundException {
        return customerRepository.findByIdForUpdate(customerId)
                .orElseThrow(() -> new ResourceNotFoundException("Customer", customerId));
    }

    private CustomerAccountEntryEntity saveLedgerEntry(CustomerAccountEntryEntity entry) throws BusinessException {
        try {
            CustomerAccountEntryEntity saved = entryRepository.save(entry);
            entryRepository.flush();
            return saved;
        } catch (DataIntegrityViolationException ex) {
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            String detail = String.valueOf(ex.getMostSpecificCause().getMessage());
            if (detail.contains("uq_cae_one_active_charge_per_order")) {
                throw new BusinessException("Ya existe un cargo activo para esta orden de producción.");
            }
            if (detail.contains("uq_cae_one_active_charge_per_shipment")) {
                throw new BusinessException("Ya existe un cargo activo para este envío.");
            }
            if (detail.contains("uq_cae_one_active_adjustment_per_shipment")) {
                throw new BusinessException("Ya existe un ajuste de envío activo para este parcial.");
            }
            if (detail.contains("chk_customer_account_entry_adjustment_links")) {
                throw new BusinessException("El ajuste de envío requiere el envío y el cargo al que aplica.");
            }
            throw ex;
        }
    }

    private CustomerAccountEntryEntity requireActiveOrderCharge(Long customerId, Long productionOrderId)
            throws BusinessException {
        List<CustomerAccountEntryEntity> charges = entryRepository.findNonVoidChargesByProductionOrderId(productionOrderId);
        CustomerAccountEntryEntity charge = charges.stream()
                .filter(c -> c.getProductShipmentId() == null)
                .filter(c -> customerId.equals(c.getCustomerId()))
                .findFirst()
                .orElse(null);
        if (charge == null) {
            throw new BusinessException("La orden no tiene un cargo activo.");
        }
        return charge;
    }

    private String kindCopiedFromCharge(CustomerAccountEntryEntity charge) {
        if (charge.getOrderKind() != null && !charge.getOrderKind().isBlank()) {
            return charge.getOrderKind();
        }
        if (charge.getProductionOrderId() == null) {
            return null;
        }
        return productionOrderRepository.findById(charge.getProductionOrderId())
                .map(this::resolveOrderKind)
                .orElse(null);
    }

    private record LineAllocation(LocalDate dueDate, BigDecimal allocatedCredit, BigDecimal lineOpenBalance) {}

    private Map<Long, LineAllocation> allocateOpenDocuments(
            CustomerEntity customer, List<CustomerAccountEntryEntity> active) {
        Map<Long, LineAllocation> result = new HashMap<>();
        Map<Long, List<ProductShipmentEntity>> shipmentsByOrder = new HashMap<>();
        for (CustomerAccountEntryEntity charge : active) {
            if (!TYPE_CHARGE.equalsIgnoreCase(charge.getEntryType()) || charge.getId() == null) {
                continue;
            }
            List<ProductShipmentEntity> shipments = charge.getProductionOrderId() == null
                    ? List.of()
                    : shipmentsByOrder.computeIfAbsent(
                            charge.getProductionOrderId(), productShipmentRepository::findByProductionOrderId);
            Map<Long, ProductShipmentEntity> shipmentById = new HashMap<>();
            for (ProductShipmentEntity shipment : shipments) {
                shipmentById.putIfAbsent(shipment.getId(), shipment);
            }
            List<CustomerAccountEntryEntity> targets = new ArrayList<>();
            targets.add(charge);
            for (CustomerAccountEntryEntity entry : active) {
                if (isActiveAdjustmentOf(charge, entry)) {
                    targets.add(entry);
                }
            }
            targets.sort(Comparator
                    .comparing((CustomerAccountEntryEntity entry) -> dueDateOf(customer, charge, entry, shipmentById, shipments),
                            Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(CustomerAccountEntryEntity::getId, Comparator.nullsLast(Long::compareTo)));
            BigDecimal remaining = computeAppliedCredits(charge, active);
            for (CustomerAccountEntryEntity target : targets) {
                BigDecimal amount = target.getAmount() != null ? target.getAmount() : BigDecimal.ZERO;
                BigDecimal allocated = remaining.min(amount).max(BigDecimal.ZERO);
                remaining = remaining.subtract(allocated);
                result.put(target.getId(), new LineAllocation(
                        dueDateOf(customer, charge, target, shipmentById, shipments),
                        allocated.setScale(2, RoundingMode.HALF_UP),
                        amount.subtract(allocated).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP)));
            }
        }
        return result;
    }

    private LocalDate dueDateOf(
            CustomerEntity customer,
            CustomerAccountEntryEntity charge,
            CustomerAccountEntryEntity entry,
            Map<Long, ProductShipmentEntity> shipmentById,
            List<ProductShipmentEntity> orderShipments) {
        int days = customer != null && customer.getCreditDays() != null ? customer.getCreditDays() : 0;
        if (TYPE_CHARGE_ADJUSTMENT.equalsIgnoreCase(entry.getEntryType())) {
            ProductShipmentEntity shipment = entry.getProductShipmentId() == null
                    ? null
                    : shipmentById.get(entry.getProductShipmentId());
            LocalDate ship = shipDate(shipment);
            return ship == null ? null : ship.plusDays(days);
        }
        if (entry.getProductShipmentId() != null) {
            // Cargo por despacho: vence a los días de crédito de la salida de su propio envío.
            ProductShipmentEntity own = shipmentById.get(entry.getProductShipmentId());
            if (own == null) {
                own = orderShipments.stream()
                        .filter(s -> entry.getProductShipmentId().equals(s.getId()))
                        .findFirst()
                        .orElse(null);
            }
            if (own == null && entry.getProductionOrderId() == null) {
                // Envío directo LF: no tiene orden de la cual sacar sus envíos.
                own = productShipmentRepository.findById(entry.getProductShipmentId()).orElse(null);
            }
            LocalDate sent = shipDate(own);
            return sent == null ? null : sent.plusDays(days);
        }
        if (!CHARGE_DUE_FROM_FIRST_SHIPMENT) {
            return entry.getEntryDate() == null ? null : entry.getEntryDate().plusDays(days);
        }
        LocalDate first = orderShipments.stream()
                .map(this::shipDate)
                .filter(Objects::nonNull)
                .min(LocalDate::compareTo)
                .orElse(null);
        return first == null ? null : first.plusDays(days);
    }

    private LocalDate chargeDueDate(
            CustomerAccountEntryEntity charge, CustomerEntity customer, List<ProductShipmentEntity> shipments) {
        return dueDateOf(customer, charge, charge, Map.of(), shipments == null ? List.of() : shipments);
    }

    private LocalDate shipDate(ProductShipmentEntity shipment) {
        return shipment != null && shipment.getSentAt() != null ? shipment.getSentAt().toLocalDate() : null;
    }

    private static boolean isDebitType(String entryType) {
        return TYPE_CHARGE.equalsIgnoreCase(entryType)
                || TYPE_OPENING_BALANCE.equalsIgnoreCase(entryType)
                || TYPE_CHARGE_ADJUSTMENT.equalsIgnoreCase(entryType);
    }

    private static boolean isCreditType(String entryType) {
        return TYPE_PAYMENT.equalsIgnoreCase(entryType)
                || TYPE_CREDIT_NOTE.equalsIgnoreCase(entryType)
                || TYPE_RETURN.equalsIgnoreCase(entryType);
    }

    /**
     * Monto que reduce el saldo del documento: bruto cobrado (incluye descuento al cobrar).
     * El efectivo neto queda en {@link CustomerAccountEntryEntity#getAmount()}.
     */
    private BigDecimal resolveAppliedCreditAmount(CustomerAccountEntryEntity entry) {
        if (entry == null || !isCreditType(entry.getEntryType())) {
            return BigDecimal.ZERO;
        }
        if (entry.getGrossCollectedAmount() != null && entry.getGrossCollectedAmount().compareTo(BigDecimal.ZERO) > 0) {
            return entry.getGrossCollectedAmount().setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal amount = entry.getAmount() != null ? entry.getAmount() : BigDecimal.ZERO;
        BigDecimal discount = entry.getPaymentDiscountAmount() != null ? entry.getPaymentDiscountAmount() : BigDecimal.ZERO;
        if (discount.compareTo(BigDecimal.ZERO) > 0) {
            return amount.add(discount).setScale(2, RoundingMode.HALF_UP);
        }
        return amount.setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal resolveAppliedCreditAmount(String entryType, CustomerAccountEntryRequest request, BigDecimal netAmount) {
        if (!isCreditType(entryType)) {
            return netAmount != null ? netAmount : BigDecimal.ZERO;
        }
        if (request.getGrossCollectedAmount() != null && request.getGrossCollectedAmount().compareTo(BigDecimal.ZERO) > 0) {
            return request.getGrossCollectedAmount().setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal discount = request.getPaymentDiscountAmount() != null ? request.getPaymentDiscountAmount() : BigDecimal.ZERO;
        if (discount.compareTo(BigDecimal.ZERO) > 0 && netAmount != null) {
            return netAmount.add(discount).setScale(2, RoundingMode.HALF_UP);
        }
        return netAmount != null ? netAmount.setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO;
    }

    private static String normalizeEntryType(String raw) throws BusinessException {
        if (raw == null || raw.isBlank()) {
            throw new BusinessException("Tipo de movimiento requerido.");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        if (!Set.of(TYPE_CHARGE, TYPE_PAYMENT, TYPE_CREDIT_NOTE, TYPE_OPENING_BALANCE, TYPE_RETURN, TYPE_CHARGE_ADJUSTMENT)
                .contains(normalized)) {
            throw new BusinessException("Tipo de movimiento no válido: " + raw);
        }
        return normalized;
    }

    private static boolean matchesSearch(CustomerEntity customer, String searchNorm) {
        return contains(customer.getName(), searchNorm)
                || contains(customer.getLegacyCode(), searchNorm)
                || contains(customer.getNit(), searchNorm)
                || contains(customer.getPhone(), searchNorm)
                || contains(customer.getEmail(), searchNorm);
    }

    private static boolean contains(String value, String searchNorm) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(searchNorm);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static BigDecimal scaleOrNull(BigDecimal value) {
        return value != null ? value.setScale(2, RoundingMode.HALF_UP) : null;
    }

    private static BigDecimal scalePercentOrNull(BigDecimal value) {
        return value != null ? value.setScale(4, RoundingMode.HALF_UP) : null;
    }

    @SafeVarargs
    private static <T> T firstNonNull(T... values) {
        for (T value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            String trimmed = trimToNull(value);
            if (trimmed != null) {
                return trimmed;
            }
        }
        return null;
    }

    private String resolveOrderCode(Long productionOrderId) {
        if (productionOrderId == null) {
            return null;
        }
        return productionOrderRepository.findById(productionOrderId)
                .map(ProductionOrderEntity::getCode)
                .orElse(null);
    }

    private CustomerAccountEntryResponse toEntryResponse(CustomerAccountEntryEntity entity) {
        return CustomerAccountEntryResponse.builder()
                .id(entity.getId())
                .customerId(entity.getCustomerId())
                .entryType(entity.getEntryType())
                .entryDate(entity.getEntryDate())
                .amount(entity.getAmount())
                .reference(entity.getReference())
                .description(entity.getDescription())
                .paymentMethod(entity.getPaymentMethod())
                .movementConceptCode(entity.getMovementConceptCode())
                .receiptNumber(entity.getReceiptNumber())
                .collectionDate(entity.getCollectionDate())
                .paymentDiscountAmount(entity.getPaymentDiscountAmount())
                .paymentDiscountPercent(entity.getPaymentDiscountPercent())
                .grossCollectedAmount(entity.getGrossCollectedAmount())
                .appliedToEntryId(entity.getAppliedToEntryId())
                .reassignedFromEntryId(entity.getReassignedFromEntryId())
                .invoiceNumber(entity.getInvoiceNumber())
                .documentNumber(entity.getDocumentNumber())
                .returnVoucherNumber(entity.getReturnVoucherNumber())
                .returnDate(entity.getReturnDate())
                .returnReason(entity.getReturnReason())
                .productionOrderId(entity.getProductionOrderId())
                .productionOrderCode(resolveOrderCode(entity.getProductionOrderId()))
                .partialReleaseId(entity.getPartialReleaseId())
                .productShipmentId(entity.getProductShipmentId())
                .vendorShipmentNumber(entity.getVendorShipmentNumber())
                .orderKind(resolveEntryOrderKind(entity, new HashMap<>()))
                .status(entity.getStatus())
                .voidedAt(entity.getVoidedAt())
                .voidedBy(entity.getVoidedBy())
                .voidedByName(resolveUserName(entity.getVoidedBy()))
                .voidReason(entity.getVoidReason())
                .createdAt(entity.getCreatedAt())
                .createdBy(entity.getCreatedBy())
                .createdByName(resolveUserName(entity.getCreatedBy()))
                .build();
    }

    private String resolveUserName(Long userId) {
        if (userId == null) {
            return null;
        }
        return userRepository.findById(userId)
                .map(u -> {
                    String full = String.join(" ",
                            Optional.ofNullable(u.getFirstName()).orElse("").trim(),
                            Optional.ofNullable(u.getLastName()).orElse("").trim()).trim();
                    return full.isEmpty() ? u.getUsername() : full;
                })
                .orElse(null);
    }

    private static RouteMeta resolveRouteMeta(String routeLocationCode) {
        if (routeLocationCode == null || routeLocationCode.isBlank()) {
            return new RouteMeta(null, null, null);
        }
        return DeliveryRouteCatalog.parseRouteLocationCode(routeLocationCode)
                .map(p -> new RouteMeta(p.regionCode(), p.routeNumber(), p.label()))
                .orElse(new RouteMeta(null, null, routeLocationCode.trim().toUpperCase(Locale.ROOT)));
    }

    private record RouteMeta(String regionCode, Integer routeNumber, String label) {
    }

    private static class OrderMeta {
        private final String baseObservations;
        private final BigDecimal shippingCost;
        private final List<PackingItem> packingItems;

        private OrderMeta(String baseObservations, BigDecimal shippingCost, List<PackingItem> packingItems) {
            this.baseObservations = baseObservations;
            this.shippingCost = shippingCost != null ? shippingCost : BigDecimal.ZERO;
            this.packingItems = packingItems != null ? packingItems : List.of();
        }
    }

    private static class PackingItem {
        private final BigDecimal quantity;
        private final BigDecimal unitPrice;

        private PackingItem(BigDecimal quantity, BigDecimal unitPrice) {
            this.quantity = quantity != null ? quantity : BigDecimal.ZERO;
            this.unitPrice = unitPrice != null ? unitPrice : BigDecimal.ZERO;
        }
    }
}
