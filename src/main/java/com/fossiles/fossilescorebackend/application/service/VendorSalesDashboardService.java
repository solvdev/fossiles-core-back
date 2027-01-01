package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.response.SalesSourceDetailResponse;
import com.fossiles.fossilescorebackend.application.dto.response.SalesSourceDetailResponse.AgingBucket;
import com.fossiles.fossilescorebackend.application.dto.response.SalesSourceDetailResponse.SaleRow;
import com.fossiles.fossilescorebackend.application.dto.response.SalesSourceDetailResponse.VendorCustomerRow;
import com.fossiles.fossilescorebackend.application.dto.response.SalesSourceDetailResponse.VendorReceivables;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.CustomerAccountService.DispatchedProductLine;
import com.fossiles.fossilescorebackend.application.service.CustomerAccountService.LfLedgerEntry;
import com.fossiles.fossilescorebackend.application.service.SalesDashboardSupport.BreakdownAccumulator;
import com.fossiles.fossilescorebackend.application.service.SalesDashboardSupport.DateRange;
import com.fossiles.fossilescorebackend.application.service.SalesDashboardSupport.ProductAccumulator;
import com.fossiles.fossilescorebackend.application.service.SalesDashboardSupport.SaleFact;
import com.fossiles.fossilescorebackend.application.util.FinishedProductClassifier;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.CustomerAccountEntryEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.CustomerEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.CustomerRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductionOrderRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.DeliveryRouteCatalog;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

import static com.fossiles.fossilescorebackend.application.service.SalesDashboardSupport.*;

/**
 * Dashboard de ventas de Luis Felipe con la misma fuente que «Cuentas por cobrar LF»: una venta es un cargo por
 * despacho (lo que salió), en la fecha del cargo y por su monto, más el costo de envío que se le ajustó. Cubre las
 * OPV, las OPC (marcas y cinchos) y los envíos directos sin OP. Los saldos son los de la cartera a hoy.
 */
@Service
@RequiredArgsConstructor
public class VendorSalesDashboardService {

    static final String KIND_OPV = "OPV";
    static final String KIND_OPC = "OPC";
    static final String STATUS_PAID = "Pagado";
    static final String STATUS_PARTIAL = "Abonado";
    static final String STATUS_PENDING = "Pendiente";
    private static final String TYPE_CHARGE = "CHARGE";
    private static final String TYPE_CHARGE_ADJUSTMENT = "CHARGE_ADJUSTMENT";
    private static final String TYPE_PAYMENT = "PAYMENT";
    private static final String TYPE_RETURN = "RETURN";
    private static final String TYPE_CREDIT_NOTE = "CREDIT_NOTE";
    private static final String TYPE_OPENING_BALANCE = "OPENING_BALANCE";
    private static final BigDecimal CENT = new BigDecimal("0.005");
    private static final int CUSTOMERS_LIMIT = 200;

    private final SalesSourceLoader sourceLoader;
    private final ProductionOrderRepository productionOrderRepository;
    private final CustomerRepository customerRepository;
    private final CustomerAccountService customerAccountService;
    private final SalesDashboardCache cache;

    public SalesSourceDetailResponse getDashboard(
            LocalDate startDate, LocalDate endDate, boolean refresh) throws BusinessException {
        DateRange range = resolveRange(startDate, endDate);
        String key = SalesDashboardCache.key(CHANNEL_VENDOR, range.from(), range.to(), null);
        return cache.get(key, refresh, () -> build(range));
    }

    /** Documento de la cartera: un cargo (o saldo inicial) con sus ajustes y lo que se le ha abonado. */
    private static final class Document {
        final CustomerAccountEntryEntity head;
        final String kind;
        BigDecimal charged = BigDecimal.ZERO;
        BigDecimal shipping = BigDecimal.ZERO;
        BigDecimal credited = BigDecimal.ZERO;

        Document(CustomerAccountEntryEntity head, String kind) {
            this.head = head;
            this.kind = kind;
        }

        boolean isSale() {
            return TYPE_CHARGE.equalsIgnoreCase(head.getEntryType()) && kind != null;
        }

        BigDecimal total() {
            return charged.add(shipping);
        }

        BigDecimal pending() {
            return total().subtract(credited);
        }
    }

    /** Totales por cliente. */
    private static final class CustomerTotals {
        BigDecimal purchased = BigDecimal.ZERO;
        BigDecimal purchasedOpv = BigDecimal.ZERO;
        BigDecimal purchasedOpc = BigDecimal.ZERO;
        int documents;
        BigDecimal units = BigDecimal.ZERO;
        BigDecimal collected = BigDecimal.ZERO;
        BigDecimal netBalance = BigDecimal.ZERO;
        BigDecimal dueOpv = BigDecimal.ZERO;
        BigDecimal dueOpc = BigDecimal.ZERO;
        LocalDate oldestPending;
        LocalDate lastPurchase;
        LocalDate lastPayment;
    }

    SalesSourceDetailResponse build(DateRange range) {
        LocalDate today = today();
        LocalDate loadFrom = loadFrom(range);
        List<LfLedgerEntry> ledger = customerAccountService.loadLfLedger();

        // 1) Documentos: cada cargo con sus ajustes de envío y sus abonos.
        Map<Long, Document> documents = buildDocuments(ledger);
        Map<Long, CustomerTotals> byCustomerId = new HashMap<>();
        BigDecimal collected = BigDecimal.ZERO;
        BigDecimal collectedOpv = BigDecimal.ZERO;
        BigDecimal collectedOpc = BigDecimal.ZERO;
        BigDecimal returns = BigDecimal.ZERO;
        BigDecimal creditNotes = BigDecimal.ZERO;
        int payments = 0;
        for (LfLedgerEntry row : ledger) {
            CustomerAccountEntryEntity entry = row.entry();
            String type = upper(entry.getEntryType());
            CustomerTotals customer = byCustomerId.computeIfAbsent(entry.getCustomerId(), id -> new CustomerTotals());
            boolean credit = TYPE_PAYMENT.equals(type) || TYPE_RETURN.equals(type) || TYPE_CREDIT_NOTE.equals(type);
            if (credit) {
                BigDecimal applied = nz(customerAccountService.resolveEntryAppliedCredit(entry));
                customer.netBalance = customer.netBalance.subtract(applied);
                LocalDate date = creditDate(entry);
                if (TYPE_PAYMENT.equals(type)) {
                    customer.lastPayment = max(customer.lastPayment, date);
                }
                if (!range.contains(date) || row.kind() == null) {
                    continue;
                }
                switch (type) {
                    case TYPE_PAYMENT -> {
                        payments++;
                        collected = collected.add(applied);
                        customer.collected = customer.collected.add(applied);
                        if (KIND_OPV.equals(row.kind())) {
                            collectedOpv = collectedOpv.add(applied);
                        } else {
                            collectedOpc = collectedOpc.add(applied);
                        }
                    }
                    case TYPE_RETURN -> returns = returns.add(applied);
                    default -> creditNotes = creditNotes.add(applied);
                }
                continue;
            }
            customer.netBalance = customer.netBalance.add(nz(entry.getAmount()));
        }

        // 2) Ventas del periodo (y de la tendencia): un cargo OPV/OPC es una venta en la fecha del cargo.
        List<Document> sales = documents.values().stream()
                .filter(Document::isSale)
                .filter(d -> d.head.getEntryDate() != null && !d.head.getEntryDate().isBefore(loadFrom)
                        && !d.head.getEntryDate().isAfter(range.to()))
                .toList();
        List<Document> current = sales.stream().filter(d -> range.contains(d.head.getEntryDate())).toList();
        Map<Long, List<DispatchedProductLine>> linesByDocument = new HashMap<>();
        for (Document document : current) {
            linesByDocument.put(document.head.getId(), customerAccountService.dispatchedProductLines(document.head));
        }
        Map<Long, ProductEntity> productsById = sourceLoader.loadProductsById(linesByDocument.values().stream()
                .flatMap(List::stream)
                .map(DispatchedProductLine::productId)
                .toList());
        Map<Long, ProductionOrderEntity> ordersById = loadOrders(current);
        Map<Long, CustomerEntity> customers = loadCustomers(byCustomerId.keySet());

        List<SaleFact> facts = new ArrayList<>();
        ProductAccumulator topProducts = new ProductAccumulator();
        Map<String, ProductAccumulator> topByKind = new LinkedHashMap<>();
        topByKind.put(KIND_OPV, new ProductAccumulator());
        topByKind.put(KIND_OPC, new ProductAccumulator());
        BreakdownAccumulator byCustomer = new BreakdownAccumulator();
        BreakdownAccumulator byOrderType = new BreakdownAccumulator();
        BreakdownAccumulator byStatus = new BreakdownAccumulator();
        List<SaleRow> rows = new ArrayList<>();

        for (Document document : sales) {
            LocalDate date = document.head.getEntryDate();
            if (!range.contains(date)) {
                facts.add(SaleFact.moneyOnly(date, document.total()));
                continue;
            }
            BigDecimal productAmount = BigDecimal.ZERO;
            BigDecimal units = BigDecimal.ZERO;
            List<String> finishedNames = new ArrayList<>();
            List<DispatchedProductLine> lines = linesByDocument.getOrDefault(document.head.getId(), List.of());
            for (DispatchedProductLine line : lines) {
                if (FinishedProductClassifier.isPackaging(line.productId(), productsById)) {
                    continue;
                }
                ProductEntity product = productsById.get(line.productId());
                String name = productName(product, line.brandName());
                BigDecimal amount = nz(line.amount());
                productAmount = productAmount.add(amount);
                units = units.add(nz(line.quantity()));
                String code = product != null ? product.getCode() : null;
                topProducts.add(line.productId(), code, name, nz(line.quantity()), amount);
                topByKind.get(document.kind).add(line.productId(), code, name, nz(line.quantity()), amount);
                String baseName = FinishedProductClassifier.baseProductName(name);
                if (baseName != null && !finishedNames.contains(baseName)) {
                    finishedNames.add(baseName);
                }
            }
            // El cargo manda: si los productos valorizados no cuadran con él, el producto es lo cobrado.
            BigDecimal charged = document.charged;
            if (lines.isEmpty() || productAmount.compareTo(charged) > 0 || productAmount.signum() <= 0) {
                productAmount = charged.max(BigDecimal.ZERO);
            }
            BigDecimal packaging = charged.subtract(productAmount);
            facts.add(new SaleFact(date, document.total(), productAmount, packaging, document.shipping, units));

            Long customerId = document.head.getCustomerId();
            CustomerEntity customerEntity = customers.get(customerId);
            String customerName = customerEntity != null ? labelOrDefault(customerEntity.getName()) : NO_DATA;
            CustomerTotals totals = byCustomerId.computeIfAbsent(customerId, id -> new CustomerTotals());
            totals.purchased = totals.purchased.add(document.total());
            if (KIND_OPV.equals(document.kind)) {
                totals.purchasedOpv = totals.purchasedOpv.add(document.total());
            } else {
                totals.purchasedOpc = totals.purchasedOpc.add(document.total());
            }
            totals.documents++;
            totals.units = totals.units.add(units);
            totals.lastPurchase = max(totals.lastPurchase, date);

            String status = documentStatus(document);
            byCustomer.add("C" + customerId, customerName, document.total());
            byOrderType.add(document.kind, kindLabel(document.kind), document.total());
            byStatus.add(status, document.total());

            ProductionOrderEntity order = document.head.getProductionOrderId() != null
                    ? ordersById.get(document.head.getProductionOrderId())
                    : null;
            String origin = order != null && order.getCode() != null ? order.getCode() : "Envío directo";
            String products = productLabel(finishedNames, !lines.isEmpty(), "");
            rows.add(SaleRow.builder()
                    .id(document.head.getId())
                    .saleDate(date)
                    .reference(documentNumber(document.head))
                    .productLabel(products.isBlank() ? origin : origin + " · " + products)
                    .quantity(units)
                    .totalAmount(money(document.total()))
                    .pendingAmount(money(document.pending().max(BigDecimal.ZERO)))
                    .status(status)
                    .kind(document.kind)
                    .party(customerName)
                    .build());
        }

        // 3) Saldos a hoy por documento: pendiente por cartera y antigüedad.
        BigDecimal dueOpv = BigDecimal.ZERO;
        BigDecimal dueOpc = BigDecimal.ZERO;
        int pendingDocuments = 0;
        Map<String, BigDecimal> agingAmount = new LinkedHashMap<>();
        Map<String, Integer> agingCount = new LinkedHashMap<>();
        for (String bucket : List.of("0-30", "31-60", "61-90", "90+")) {
            agingAmount.put(bucket, BigDecimal.ZERO);
            agingCount.put(bucket, 0);
        }
        for (Document document : documents.values()) {
            BigDecimal pending = document.pending();
            if (document.kind == null || pending.compareTo(CENT) <= 0) {
                continue;
            }
            pendingDocuments++;
            CustomerTotals totals = byCustomerId.computeIfAbsent(document.head.getCustomerId(), id -> new CustomerTotals());
            if (KIND_OPV.equals(document.kind)) {
                dueOpv = dueOpv.add(pending);
                totals.dueOpv = totals.dueOpv.add(pending);
            } else {
                dueOpc = dueOpc.add(pending);
                totals.dueOpc = totals.dueOpc.add(pending);
            }
            LocalDate date = document.head.getEntryDate();
            totals.oldestPending = min(totals.oldestPending, date);
            String bucket = agingBucket(date, today);
            agingAmount.merge(bucket, pending, BigDecimal::add);
            agingCount.merge(bucket, 1, Integer::sum);
        }
        BigDecimal balanceDue = BigDecimal.ZERO;
        BigDecimal creditBalance = BigDecimal.ZERO;
        int customersWithBalance = 0;
        for (CustomerTotals totals : byCustomerId.values()) {
            if (totals.netBalance.compareTo(CENT) > 0) {
                balanceDue = balanceDue.add(totals.netBalance);
                customersWithBalance++;
            } else if (totals.netBalance.compareTo(CENT.negate()) < 0) {
                creditBalance = creditBalance.add(totals.netBalance.negate());
            }
        }
        List<AgingBucket> aging = new ArrayList<>();
        for (Map.Entry<String, BigDecimal> bucket : agingAmount.entrySet()) {
            aging.add(AgingBucket.builder()
                    .key(bucket.getKey())
                    .label(agingLabel(bucket.getKey()))
                    .amount(money(bucket.getValue()))
                    .count(agingCount.get(bucket.getKey()))
                    .build());
        }
        VendorReceivables receivables = VendorReceivables.builder()
                .balanceDue(money(balanceDue))
                .balanceDueOpv(money(dueOpv))
                .balanceDueOpc(money(dueOpc))
                .creditBalance(money(creditBalance))
                .customersWithBalance(customersWithBalance)
                .pendingDocuments(pendingDocuments)
                .collectedAmount(money(collected))
                .collectedOpv(money(collectedOpv))
                .collectedOpc(money(collectedOpc))
                .paymentsCount(payments)
                .returnsAmount(money(returns))
                .creditNotesAmount(money(creditNotes))
                .aging(aging)
                .build();

        SalesSourceDetailResponse.SourceKpis kpis = kpis(range, facts, today);
        DateRange previous = previousPeriod(range);
        Map<String, List<SalesSourceDetailResponse.BreakdownRow>> breakdowns = new LinkedHashMap<>();
        breakdowns.put("byCustomer", byCustomer.rows(kpis.getTotalAmount()));
        breakdowns.put("byOrderType", byOrderType.rows(kpis.getTotalAmount()));
        breakdowns.put("byStatus", byStatus.rows(kpis.getTotalAmount()));
        Map<String, List<SalesSourceDetailResponse.ProductRank>> topProductsByKind = new LinkedHashMap<>();
        topByKind.forEach((kind, accumulator) -> topProductsByKind.put(kind, accumulator.top(TOP_PRODUCTS_LIMIT)));

        return SalesSourceDetailResponse.builder()
                .channel(CHANNEL_VENDOR)
                .label("Vendedor LF")
                .startDate(range.from())
                .endDate(range.to())
                .previousStartDate(previous.from())
                .previousEndDate(previous.to())
                .kpis(kpis)
                .dailySeries(dailySeries(range, facts))
                .monthlyTrend(monthlyTrend(range.to(), facts))
                .topProducts(topProducts.top(TOP_PRODUCTS_LIMIT))
                .topProductsByKind(topProductsByKind)
                .recentSales(rows.stream()
                        .sorted(Comparator.comparing(SaleRow::getSaleDate, Comparator.nullsLast(Comparator.reverseOrder()))
                                .thenComparing(SaleRow::getId, Comparator.reverseOrder()))
                        .limit(RECENT_SALES_LIMIT)
                        .toList())
                .breakdowns(breakdowns)
                .receivables(receivables)
                .customers(customerRows(byCustomerId, customers))
                .kioskOptions(null)
                .build();
    }

    /**
     * Despacho de Luis Felipe (cargo OPV/OPC) para el listado unificado de ventas.
     *
     * @param total   cargo más el costo de envío ajustado
     * @param pending lo que falta cobrar del documento
     */
    record VendorDispatch(CustomerAccountEntryEntity charge, String kind, BigDecimal total, BigDecimal pending) {
    }

    /** Despachos LF con fecha de cargo en el rango, con el mismo cálculo de la pestaña Vendedor LF. */
    List<VendorDispatch> dispatchesBetween(LocalDate from, LocalDate to) {
        List<VendorDispatch> dispatches = new ArrayList<>();
        for (Document document : buildDocuments(customerAccountService.loadLfLedger()).values()) {
            LocalDate date = document.head.getEntryDate();
            if (!document.isSale() || date == null || date.isBefore(from) || date.isAfter(to)) {
                continue;
            }
            dispatches.add(new VendorDispatch(document.head, document.kind, money(document.total()),
                    money(document.pending().max(BigDecimal.ZERO))));
        }
        return dispatches;
    }

    /** Despachos de una página del listado: orden de origen, productos, unidades y nombre del cliente. */
    record DispatchDetail(String orderCode, List<String> productNames, BigDecimal units, String customerName) {
    }

    Map<Long, DispatchDetail> describeDispatches(Collection<CustomerAccountEntryEntity> charges) {
        Map<Long, List<DispatchedProductLine>> linesByCharge = new HashMap<>();
        for (CustomerAccountEntryEntity charge : charges) {
            linesByCharge.put(charge.getId(), customerAccountService.dispatchedProductLines(charge));
        }
        Map<Long, ProductEntity> productsById = sourceLoader.loadProductsById(linesByCharge.values().stream()
                .flatMap(List::stream)
                .map(DispatchedProductLine::productId)
                .toList());
        Set<Long> orderIds = charges.stream().map(CustomerAccountEntryEntity::getProductionOrderId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
        Map<Long, String> orderCodes = new HashMap<>();
        if (!orderIds.isEmpty()) {
            productionOrderRepository.findAllById(orderIds).forEach(o -> orderCodes.put(o.getId(), o.getCode()));
        }
        Map<Long, CustomerEntity> customers = loadCustomers(charges.stream()
                .map(CustomerAccountEntryEntity::getCustomerId).toList());
        Map<Long, DispatchDetail> details = new HashMap<>();
        for (CustomerAccountEntryEntity charge : charges) {
            List<String> names = new ArrayList<>();
            BigDecimal units = BigDecimal.ZERO;
            for (DispatchedProductLine line : linesByCharge.getOrDefault(charge.getId(), List.of())) {
                if (FinishedProductClassifier.isPackaging(line.productId(), productsById)) {
                    continue;
                }
                units = units.add(nz(line.quantity()));
                String base = FinishedProductClassifier.baseProductName(
                        productName(productsById.get(line.productId()), line.brandName()));
                if (base != null && !names.contains(base)) {
                    names.add(base);
                }
            }
            CustomerEntity customer = customers.get(charge.getCustomerId());
            String orderCode = charge.getProductionOrderId() != null ? orderCodes.get(charge.getProductionOrderId()) : null;
            details.put(charge.getId(), new DispatchDetail(
                    orderCode != null ? orderCode : "Envío directo",
                    names,
                    units,
                    customer != null ? labelOrDefault(customer.getName()) : NO_DATA));
        }
        return details;
    }

    static String dispatchReference(CustomerAccountEntryEntity charge) {
        return documentNumber(charge);
    }

    /** Cada cargo (o saldo inicial) con sus ajustes de envío y lo que se le ha abonado. */
    private Map<Long, Document> buildDocuments(List<LfLedgerEntry> ledger) {
        Map<Long, Document> documents = new LinkedHashMap<>();
        for (LfLedgerEntry row : ledger) {
            CustomerAccountEntryEntity entry = row.entry();
            if (entry.getId() != null && entry.getId().equals(row.documentId())) {
                documents.put(entry.getId(), new Document(entry, row.kind()));
            }
        }
        for (LfLedgerEntry row : ledger) {
            Document document = row.documentId() != null ? documents.get(row.documentId()) : null;
            if (document == null) {
                continue;
            }
            CustomerAccountEntryEntity entry = row.entry();
            String type = upper(entry.getEntryType());
            if (TYPE_PAYMENT.equals(type) || TYPE_RETURN.equals(type) || TYPE_CREDIT_NOTE.equals(type)) {
                document.credited = document.credited.add(nz(customerAccountService.resolveEntryAppliedCredit(entry)));
            } else if (TYPE_CHARGE_ADJUSTMENT.equals(type)) {
                document.shipping = document.shipping.add(nz(entry.getAmount()));
            } else {
                document.charged = document.charged.add(nz(entry.getAmount()));
            }
        }
        return documents;
    }

    /** Clientes con compra en el periodo o con saldo; primero los que más compraron, luego los que más deben. */
    private static List<VendorCustomerRow> customerRows(
            Map<Long, CustomerTotals> byCustomerId, Map<Long, CustomerEntity> customers) {
        List<VendorCustomerRow> rows = new ArrayList<>();
        for (Map.Entry<Long, CustomerTotals> item : byCustomerId.entrySet()) {
            CustomerTotals totals = item.getValue();
            BigDecimal due = totals.netBalance.max(BigDecimal.ZERO);
            if (totals.documents == 0 && due.compareTo(CENT) <= 0 && totals.collected.signum() == 0) {
                continue;
            }
            CustomerEntity customer = customers.get(item.getKey());
            rows.add(VendorCustomerRow.builder()
                    .customerId(item.getKey())
                    .customerName(customer != null ? labelOrDefault(customer.getName()) : NO_DATA)
                    .routeLabel(customer != null ? routeLabel(customer.getRouteLocationCode()) : null)
                    .purchasedAmount(money(totals.purchased))
                    .purchasedOpv(money(totals.purchasedOpv))
                    .purchasedOpc(money(totals.purchasedOpc))
                    .documents(totals.documents)
                    .units(money(totals.units))
                    .collectedAmount(money(totals.collected))
                    .balanceDue(money(due))
                    .balanceDueOpv(money(totals.dueOpv))
                    .balanceDueOpc(money(totals.dueOpc))
                    .oldestPendingDate(due.compareTo(CENT) > 0 ? totals.oldestPending : null)
                    .lastPurchaseDate(totals.lastPurchase)
                    .lastPaymentDate(totals.lastPayment)
                    .build());
        }
        rows.sort(Comparator.comparing(VendorCustomerRow::getPurchasedAmount, Comparator.reverseOrder())
                .thenComparing(VendorCustomerRow::getBalanceDue, Comparator.reverseOrder())
                .thenComparing(VendorCustomerRow::getCustomerName, String.CASE_INSENSITIVE_ORDER));
        return rows.size() > CUSTOMERS_LIMIT ? rows.subList(0, CUSTOMERS_LIMIT) : rows;
    }

    private Map<Long, ProductionOrderEntity> loadOrders(List<Document> documents) {
        Set<Long> ids = documents.stream()
                .map(d -> d.head.getProductionOrderId())
                .filter(Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, ProductionOrderEntity> orders = new HashMap<>();
        for (ProductionOrderEntity order : productionOrderRepository.findAllById(ids)) {
            orders.put(order.getId(), order);
        }
        return orders;
    }

    private Map<Long, CustomerEntity> loadCustomers(Collection<Long> ids) {
        Set<Long> customerIds = ids.stream().filter(Objects::nonNull).collect(Collectors.toCollection(LinkedHashSet::new));
        if (customerIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, CustomerEntity> customers = new HashMap<>();
        for (CustomerEntity customer : customerRepository.findAllById(customerIds)) {
            customers.put(customer.getId(), customer);
        }
        return customers;
    }

    static String documentStatus(Document document) {
        BigDecimal pending = document.pending();
        if (pending.compareTo(CENT) <= 0) {
            return STATUS_PAID;
        }
        return document.credited.signum() > 0 ? STATUS_PARTIAL : STATUS_PENDING;
    }

    static String kindLabel(String kind) {
        return KIND_OPC.equals(kind) ? "OPC marcas y cinchos" : "OPV Fossiles";
    }

    static String agingBucket(LocalDate date, LocalDate today) {
        long days = date != null ? ChronoUnit.DAYS.between(date, today) : 0;
        if (days <= 30) {
            return "0-30";
        }
        if (days <= 60) {
            return "31-60";
        }
        return days <= 90 ? "61-90" : "90+";
    }

    private static String agingLabel(String key) {
        return switch (key) {
            case "0-30" -> "Hasta 30 días";
            case "31-60" -> "31 a 60 días";
            case "61-90" -> "61 a 90 días";
            default -> "Más de 90 días";
        };
    }

    private static String documentNumber(CustomerAccountEntryEntity entry) {
        for (String value : List.of(
                Objects.toString(entry.getVendorShipmentNumber(), ""),
                Objects.toString(entry.getInvoiceNumber(), ""),
                Objects.toString(entry.getDocumentNumber(), ""),
                Objects.toString(entry.getReference(), ""))) {
            if (!value.isBlank()) {
                return value.trim();
            }
        }
        return "Cargo " + entry.getId();
    }

    private static String productName(ProductEntity product, String brandName) {
        if (product != null && product.getName() != null && !product.getName().isBlank()) {
            return product.getName();
        }
        return brandName != null && !brandName.isBlank() ? brandName.trim() : "Producto";
    }

    private static String routeLabel(String routeLocationCode) {
        if (routeLocationCode == null || routeLocationCode.isBlank()) {
            return null;
        }
        return DeliveryRouteCatalog.parseRouteLocationCode(routeLocationCode)
                .map(DeliveryRouteCatalog.ParsedRouteLocation::label)
                .orElse(routeLocationCode.trim().toUpperCase(Locale.ROOT));
    }

    private static LocalDate creditDate(CustomerAccountEntryEntity entry) {
        return entry.getCollectionDate() != null ? entry.getCollectionDate() : entry.getEntryDate();
    }

    private static String upper(String value) {
        return value != null ? value.trim().toUpperCase(Locale.ROOT) : "";
    }

    private static LocalDate max(LocalDate a, LocalDate b) {
        if (a == null) {
            return b;
        }
        return b != null && b.isAfter(a) ? b : a;
    }

    private static LocalDate min(LocalDate a, LocalDate b) {
        if (a == null) {
            return b;
        }
        return b != null && b.isBefore(a) ? b : a;
    }
}
