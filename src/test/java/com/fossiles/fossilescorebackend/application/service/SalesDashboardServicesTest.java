package com.fossiles.fossilescorebackend.application.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.dto.response.SalesConsolidatedResponse;
import com.fossiles.fossilescorebackend.application.dto.response.SalesSourceDetailResponse;
import com.fossiles.fossilescorebackend.application.dto.response.SalesSourceDetailResponse.BreakdownRow;
import com.fossiles.fossilescorebackend.application.dto.response.SalesSourceDetailResponse.SourceKpis;
import com.fossiles.fossilescorebackend.application.service.SalesDashboardSupport.DateRange;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.*;
import com.fossiles.fossilescorebackend.infrastructure.persistence.projection.KioskSaleHeaderRow;
import com.fossiles.fossilescorebackend.infrastructure.persistence.projection.KioskSaleItemRow;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.*;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SalesDashboardServicesTest {

    private final LocalDate today = SalesDashboardSupport.today();
    private final DateRange range = new DateRange(today.minusDays(9), today);
    private final LocalDate previousDay = today.minusDays(15);
    private final LocalDate trendDay = today.minusMonths(3);

    private KioskSaleRepository kioskSaleRepository;
    private KioskSaleItemRepository kioskSaleItemRepository;
    private OnlineSaleRepository onlineSaleRepository;
    private OnlineSaleItemRepository onlineSaleItemRepository;
    private ProductionOrderRepository productionOrderRepository;
    private ProductionOrderItemRepository productionOrderItemRepository;
    private ProductRepository productRepository;
    private LocationRepository locationRepository;
    private CustomerRepository customerRepository;
    private KioskSiteRepository kioskSiteRepository;
    private KioskPosSalesAggregateRepository posAggregateRepository;
    private KioskDailySalesHistRepository histRepository;
    private SalesDashboardCache cache;
    private CustomerAccountService customerAccountService;
    private CustomerAccountService lfLedgerService;

    private SalesSourceLoader loader;
    private KioskSalesDashboardService kioskService;
    private OnlineSalesDashboardService onlineService;
    private VendorSalesDashboardService vendorService;

    @BeforeEach
    void setUp() {
        kioskSaleRepository = mock(KioskSaleRepository.class);
        kioskSaleItemRepository = mock(KioskSaleItemRepository.class);
        onlineSaleRepository = mock(OnlineSaleRepository.class);
        onlineSaleItemRepository = mock(OnlineSaleItemRepository.class);
        productionOrderRepository = mock(ProductionOrderRepository.class);
        productionOrderItemRepository = mock(ProductionOrderItemRepository.class);
        productRepository = mock(ProductRepository.class);
        locationRepository = mock(LocationRepository.class);
        customerRepository = mock(CustomerRepository.class);
        kioskSiteRepository = mock(KioskSiteRepository.class);
        posAggregateRepository = mock(KioskPosSalesAggregateRepository.class);
        histRepository = mock(KioskDailySalesHistRepository.class);
        cache = mock(SalesDashboardCache.class);
        customerAccountService = new CustomerAccountService(
                mock(CustomerAccountEntryRepository.class),
                customerRepository,
                productionOrderRepository,
                productionOrderItemRepository,
                mock(ProductionOrderPartialReleaseRepository.class),
                mock(ProductionOrderPartialReleaseLineRepository.class),
                mock(ProductShipmentRepository.class),
                mock(ProductShipmentDetailRepository.class),
                productRepository,
                mock(UserRepository.class),
                mock(SecurityUtil.class),
                new ObjectMapper());

        loader = new SalesSourceLoader(kioskSaleRepository, onlineSaleRepository, productionOrderRepository,
                productRepository, customerAccountService);
        kioskService = new KioskSalesDashboardService(loader, kioskSaleItemRepository, locationRepository,
                kioskSiteRepository, new KioskSalesSourceResolver(posAggregateRepository, histRepository), cache);
        onlineService = new OnlineSalesDashboardService(loader, onlineSaleItemRepository, cache);
        lfLedgerService = mock(CustomerAccountService.class);
        vendorService = new VendorSalesDashboardService(
                loader, productionOrderRepository, customerRepository, lfLedgerService, cache);

        when(locationRepository.findAllById(anyCollection())).thenReturn(List.of(
                LocationEntity.builder().id(10L).code("K10").name("Kiosko Norte POS").build(),
                LocationEntity.builder().id(11L).code("K11").name("Kiosko Sur POS").build()));
        // Sitios de Finanzas kioscos ligados a las locations POS 10 y 11, sin histórico (solo POS).
        when(kioskSiteRepository.findAllByExcludeFromReportsFalseOrderBySortOrderAscNameAsc()).thenReturn(List.of(
                KioskSalesTestFixtures.site(1L, "Kiosko Norte", 10L),
                KioskSalesTestFixtures.site(2L, "Kiosko Sur", 11L)));
        KioskSalesTestFixtures.stubHist(histRepository, List.of());
    }

    // ---------------------------------------------------------------- kioskos

    private KioskSaleHeaderRow kioskHeader(long id, long kioskId, LocalDate date, String total, String status, boolean test) {
        return new KioskSaleHeaderRow(id, "V-" + id, kioskId, date, date.atTime(12, 0), "EFECTIVO", status,
                BigDecimal.ONE, new BigDecimal(total), test);
    }

    private KioskSaleItemRow kioskItem(long saleId, Long productId, String code, String name, String qty, String line) {
        return new KioskSaleItemRow(saleId, productId, code, name, new BigDecimal(qty), new BigDecimal(line));
    }

    /**
     * Ventas POS de los sitios 1 (location 10) y 2 (location 11). El dinero sale de la fuente de Finanzas
     * (aquí solo POS: sin histórico) y el detalle de las mismas ventas, igual que en la base de datos.
     */
    private void stubKioskData() {
        List<KioskSaleHeaderRow> headers = List.of(
                kioskHeader(1, 10, today, "300.00", "COMPLETED", false),
                kioskHeader(2, 11, today.minusDays(3), "100.00", "COMPLETED", false),
                kioskHeader(3, 10, previousDay, "200.00", "COMPLETED", false),
                kioskHeader(4, 10, trendDay, "500.00", "COMPLETED", false),
                kioskHeader(5, 10, today, "9999.00", "CANCELLED", false),
                kioskHeader(6, 10, today, "9999.00", "VOID", false),
                kioskHeader(7, 10, today, "9999.00", "COMPLETED", true));
        stubKioskPos(headers, List.of(
                kioskItem(1, 1L, "CIN-01", "Cincho T.42", "2", "250.00"),
                kioskItem(1, 90L, "SUM-BOLSA", "Bolsa", "1", "50.00"),
                kioskItem(2, 1L, "CIN-01", "Cincho T.44", "1", "100.00"),
                kioskItem(5, 1L, "CIN-01", "Cincho", "50", "9999.00")));
    }

    private void stubKioskPos(List<KioskSaleHeaderRow> headers, List<KioskSaleItemRow> items) {
        KioskSalesTestFixtures.stubPosSales(kioskSaleRepository, posAggregateRepository, headers);
        KioskSalesTestFixtures.stubPosItems(kioskSaleItemRepository, headers, items);
    }

    @Test
    void kioskPackagingCountsAsMoneyButNotUnitsNorRanking() throws Exception {
        stubKioskData();

        SalesSourceDetailResponse result = kioskService.build(range, null, null);
        SourceKpis kpis = result.getKpis();

        assertThat(kpis.getTotalAmount()).isEqualByComparingTo("400.00");
        assertThat(kpis.getPackagingAmount()).isEqualByComparingTo("50.00");
        assertThat(kpis.getProductAmount()).isEqualByComparingTo("350.00");
        assertThat(kpis.getShippingAmount()).isEqualByComparingTo("0");
        assertThat(kpis.getHistoricalAmount()).isEqualByComparingTo("0");
        assertThat(kpis.getUnitsFinished()).isEqualByComparingTo("3");
        assertThat(result.getTopProducts()).hasSize(1);
        assertThat(result.getTopProducts().get(0).getProductName()).isEqualTo("Cincho");
        assertThat(result.getTopProducts().get(0).getUnits()).isEqualByComparingTo("3");
        assertThat(result.getTopProducts().get(0).getAmount()).isEqualByComparingTo("350.00");
        assertSplitAddsUp(kpis);
    }

    @Test
    void kioskExcludesCancelledVoidAndTestSales() throws Exception {
        stubKioskData();

        SalesSourceDetailResponse result = kioskService.build(range, null, null);

        assertThat(result.getKpis().getSalesCount()).isEqualTo(2);
        assertThat(result.getKpis().getTotalAmount()).isEqualByComparingTo("400.00");
        assertThat(result.getRecentSales()).extracting(SalesSourceDetailResponse.SaleRow::getId)
                .containsExactlyInAnyOrder(1L, 2L);
    }

    @Test
    void kioskPreviousPeriodGrowthTodayAndLoadsOnce() throws Exception {
        stubKioskData();

        SalesSourceDetailResponse result = kioskService.build(range, null, null);
        SourceKpis kpis = result.getKpis();

        assertThat(kpis.getPreviousTotalAmount()).isEqualByComparingTo("200.00");
        assertThat(kpis.getGrowthPercent()).isEqualByComparingTo("100.0");
        assertThat(kpis.getDailyAmount()).isEqualByComparingTo("300.00");
        assertThat(kpis.getAvgTicket()).isEqualByComparingTo("200.00");
        assertThat(result.getPreviousEndDate()).isEqualTo(range.from().minusDays(1));

        verify(kioskSaleRepository, times(1)).findHeaderRowsBySaleDateBetween(any(), any());
        verify(kioskSaleItemRepository, times(1)).findRowsBySaleDateBetween(any(), any());
        verify(kioskSaleItemRepository, never()).findByKioskSaleIdOrderByIdAsc(anyLong());
        verify(kioskSaleRepository, never()).findBySaleDateBetweenOrderBySoldAtDesc(any(), any());
        verify(productRepository, never()).findAll();
    }

    @Test
    void kioskMoneyLoadRangeCoversPreviousPeriodAndTrendStartButPosDetailIsCurrentPeriodOnly() throws Exception {
        stubKioskData();

        kioskService.build(range, null, null);

        // El dinero (periodo anterior + tendencia) viene de la fuente de Finanzas en un solo rango amplio...
        LocalDate expectedFrom = SalesDashboardSupport.loadFrom(range);
        verify(posAggregateRepository).sumRealSalesByLocationAndDate(anyCollection(), eq(expectedFrom), eq(today));
        verify(histRepository).findBySitesAndRange(anyCollection(), eq(expectedFrom), eq(today));
        assertThat(expectedFrom).isBeforeOrEqualTo(YearMonth.from(today).minusMonths(5).atDay(1));
        assertThat(expectedFrom).isBeforeOrEqualTo(range.from().minusDays(10));
        // ...y el detalle POS (cabeceras e ítems) solo carga el periodo actual.
        verify(kioskSaleRepository).findHeaderRowsBySaleDateBetween(range.from(), today);
        verify(kioskSaleItemRepository).findRowsBySaleDateBetween(range.from(), today);
    }

    @Test
    void kioskDailySeriesIsZeroFilledAndTrendHasSixMonths() throws Exception {
        stubKioskData();

        SalesSourceDetailResponse result = kioskService.build(range, null, null);

        assertThat(result.getDailySeries()).hasSize(10);
        assertThat(result.getDailySeries().get(0).getDate()).isEqualTo(range.from());
        assertThat(result.getDailySeries().get(9).getDate()).isEqualTo(today);
        assertThat(result.getDailySeries().get(9).getAmount()).isEqualByComparingTo("300.00");
        assertThat(result.getDailySeries().get(9).getCount()).isEqualTo(1);
        assertThat(result.getDailySeries().stream().filter(p -> p.getCount() == 0))
                .allSatisfy(p -> assertThat(p.getAmount()).isEqualByComparingTo("0"));
        assertThat(result.getDailySeries().stream().filter(p -> p.getCount() == 0).count()).isEqualTo(8);

        assertThat(result.getMonthlyTrend()).hasSize(6);
        assertThat(result.getMonthlyTrend().get(5).getYear()).isEqualTo(today.getYear());
        assertThat(result.getMonthlyTrend().get(5).getMonth()).isEqualTo(today.getMonthValue());
        assertThat(result.getMonthlyTrend().get(0).getLabel()).hasSize(3);
        BigDecimal trendSum = result.getMonthlyTrend().stream()
                .map(SalesSourceDetailResponse.TrendPoint::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(trendSum).isEqualByComparingTo("1100.00");
        YearMonth trendMonth = YearMonth.from(trendDay);
        assertThat(result.getMonthlyTrend().stream()
                .filter(p -> p.getYear() == trendMonth.getYear() && p.getMonth() == trendMonth.getMonthValue())
                .findFirst().orElseThrow().getAmount()).isGreaterThanOrEqualTo(new BigDecimal("500.00"));
    }

    @Test
    void kioskBreakdownsKioskFilterAndOptions() throws Exception {
        stubKioskData();

        SalesSourceDetailResponse all = kioskService.build(range, null, null);
        // Una fila por SITIO (key = id del sitio, label = nombre del sitio), con tickets POS en count.
        assertThat(all.getBreakdowns().get("byKiosk")).extracting(BreakdownRow::getLabel)
                .containsExactly("Kiosko Norte", "Kiosko Sur");
        assertThat(all.getBreakdowns().get("byKiosk")).extracting(BreakdownRow::getKey).containsExactly("1", "2");
        assertThat(all.getBreakdowns().get("byKiosk").get(0).getSharePercent()).isEqualByComparingTo("75.0");
        assertThat(all.getBreakdowns().get("byPaymentMethod")).hasSize(1);
        assertThat(all.getKioskOptions()).extracting(SalesSourceDetailResponse.KioskOption::getSiteId)
                .containsExactly(1L, 2L);
        assertThat(all.getKioskOptions()).extracting(SalesSourceDetailResponse.KioskOption::getKioskId)
                .containsExactly(10L, 11L);
        assertThat(all.getKioskOptions()).extracting(SalesSourceDetailResponse.KioskOption::getKioskCode)
                .containsExactly("K10", "K11");

        // Filtro legacy por location POS (kioskLocationId): se traduce al sitio ligado a esa location.
        SalesSourceDetailResponse filtered = kioskService.build(range, null, 11L);
        assertThat(filtered.getKpis().getTotalAmount()).isEqualByComparingTo("100.00");
        assertThat(filtered.getBreakdowns().get("byKiosk")).hasSize(1);
        assertThat(filtered.getKioskOptions()).hasSize(2);
        assertThat(filtered.getRecentSales().get(0).getProductLabel()).isEqualTo("Cincho");

        // Filtro por sitio (siteId): mismo resultado.
        SalesSourceDetailResponse bySite = kioskService.build(range, 2L, null);
        assertThat(bySite.getKpis().getTotalAmount()).isEqualByComparingTo("100.00");
        assertThat(bySite.getBreakdowns().get("byKiosk")).extracting(BreakdownRow::getKey).containsExactly("2");
        assertThat(bySite.getKioskOptions()).hasSize(2);
    }

    @Test
    void kioskSaleWithOnlyPackagingIsLabelledAndHasNoUnits() throws Exception {
        List<KioskSaleHeaderRow> headers = List.of(kioskHeader(1, 10, today, "50.00", "COMPLETED", false));
        stubKioskPos(headers, List.of(kioskItem(1, 90L, "SUM-BOLSA", "Bolsa", "1", "50.00")));

        SalesSourceDetailResponse result = kioskService.build(range, null, null);

        assertThat(result.getRecentSales().get(0).getProductLabel()).isEqualTo("Solo empaque");
        assertThat(result.getKpis().getUnitsFinished()).isEqualByComparingTo("0");
        assertThat(result.getKpis().getPackagingAmount()).isEqualByComparingTo("50.00");
        assertThat(result.getKpis().getProductAmount()).isEqualByComparingTo("0");
        assertThat(result.getTopProducts()).isEmpty();
    }

    @Test
    void kioskItemWithoutCodeIsClassifiedByCatalogCode() throws Exception {
        List<KioskSaleHeaderRow> headers = List.of(kioskHeader(1, 10, today, "60.00", "COMPLETED", false));
        stubKioskPos(headers, List.of(
                kioskItem(1, 90L, null, "Bolsa", "1", "10.00"),
                kioskItem(1, 91L, null, "Billetera", "1", "50.00")));
        when(productRepository.findAllById(anyCollection())).thenReturn(List.of(
                ProductEntity.builder().id(90L).code("SUM-BOLSA").build(),
                ProductEntity.builder().id(91L).code("BIL-01").build()));

        SourceKpis kpis = kioskService.build(range, null, null).getKpis();

        assertThat(kpis.getPackagingAmount()).isEqualByComparingTo("10.00");
        assertThat(kpis.getUnitsFinished()).isEqualByComparingTo("1");
    }

    // ----------------------------------------------------------------- online

    private OnlineSaleEntity onlineSale(long id, LocalDate date, String total, String shipping, String status) {
        return OnlineSaleEntity.builder().id(id).saleNumber("ON-" + id).saleDate(date)
                .totalAmount(new BigDecimal(total)).shippingCost(new BigDecimal(shipping)).status(status)
                .salesperson("Ana").socialNetwork("Instagram").paymentMethod("TARJETA_PAGADO").quantity(1)
                .build();
    }

    private OnlineSaleItemEntity onlineItem(long id, long saleId, Long productId, String code, String name, int qty, String subtotal) {
        return OnlineSaleItemEntity.builder().id(id).onlineSaleId(saleId).productId(productId).productCode(code)
                .productName(name).quantity(qty).subtotal(new BigDecimal(subtotal)).build();
    }

    private void stubOnlineData() {
        when(onlineSaleRepository.findBySaleDateBetweenOrderBySaleDateDesc(any(), any())).thenReturn(List.of(
                onlineSale(1, today, "175.00", "25.00", "ENVIADO"),
                onlineSale(2, today.minusDays(2), "100.00", "0.00", "ENTREGADO"),
                onlineSale(3, previousDay, "50.00", "0.00", "ENTREGADO"),
                onlineSale(4, trendDay, "80.00", "0.00", "ENTREGADO"),
                onlineSale(5, today, "9999.00", "0.00", "CANCELADO"),
                onlineSale(6, today, "9999.00", "0.00", "anulada")));
        when(onlineSaleItemRepository.findBySaleDateBetween(any(), any())).thenReturn(List.of(
                onlineItem(1, 1, 1L, "BIL-01", "Billetera", 2, "100.00"),
                onlineItem(2, 1, 90L, "SUM-CAJA", "Caja", 1, "50.00"),
                onlineItem(3, 2, 1L, "BIL-01", "Billetera", 1, "100.00")));
    }

    @Test
    void onlinePackagingAndShippingSplitAddUpToTotal() {
        stubOnlineData();

        SalesSourceDetailResponse result = onlineService.build(range);
        SourceKpis kpis = result.getKpis();

        assertThat(kpis.getTotalAmount()).isEqualByComparingTo("275.00");
        assertThat(kpis.getShippingAmount()).isEqualByComparingTo("25.00");
        assertThat(kpis.getPackagingAmount()).isEqualByComparingTo("50.00");
        assertThat(kpis.getProductAmount()).isEqualByComparingTo("200.00");
        assertThat(kpis.getHistoricalAmount()).isEqualTo(new BigDecimal("0.00"));
        assertThat(kpis.getUnitsFinished()).isEqualByComparingTo("3");
        assertSplitAddsUp(kpis);
        assertThat(result.getTopProducts()).hasSize(1);
        assertThat(result.getTopProducts().get(0).getProductCode()).isEqualTo("BIL-01");
        assertThat(result.getTopProducts().get(0).getUnits()).isEqualByComparingTo("3");
    }

    @Test
    void onlineExcludesCancelledAndComputesGrowthAndBreakdowns() {
        stubOnlineData();

        SalesSourceDetailResponse result = onlineService.build(range);

        assertThat(result.getKpis().getSalesCount()).isEqualTo(2);
        assertThat(result.getKpis().getPreviousTotalAmount()).isEqualByComparingTo("50.00");
        assertThat(result.getKpis().getGrowthPercent()).isEqualByComparingTo("450.0");
        assertThat(result.getKpis().getDailyAmount()).isEqualByComparingTo("175.00");
        assertThat(result.getBreakdowns()).containsOnlyKeys("bySeller", "bySocialNetwork", "byPaymentMethod", "byStatus");
        assertThat(result.getBreakdowns().get("byStatus")).extracting(BreakdownRow::getKey)
                .containsExactly("ENVIADO", "ENTREGADO");
        assertThat(result.getBreakdowns().get("bySeller").get(0).getSharePercent()).isEqualByComparingTo("100.0");
        assertThat(result.getKioskOptions()).isNull();
        assertThat(result.getRecentSales().get(0).getProductLabel()).isEqualTo("Billetera");
        verify(onlineSaleRepository, times(1)).findBySaleDateBetweenOrderBySaleDateDesc(any(), any());
        verify(onlineSaleItemRepository, times(1)).findBySaleDateBetween(any(), any());
        verify(onlineSaleItemRepository, never()).findByOnlineSaleIdOrderByIdAsc(anyLong());
    }

    @Test
    void onlineLegacySaleWithoutItemsUsesHeaderProduct() {
        OnlineSaleEntity legacy = onlineSale(1, today, "100.00", "10.00", "ENVIADO");
        legacy.setProductCode("SUM-CAJA");
        legacy.setProductName("Caja");
        when(onlineSaleRepository.findBySaleDateBetweenOrderBySaleDateDesc(any(), any())).thenReturn(List.of(legacy));
        when(onlineSaleItemRepository.findBySaleDateBetween(any(), any())).thenReturn(List.of());

        SourceKpis kpis = onlineService.build(range).getKpis();

        assertThat(kpis.getPackagingAmount()).isEqualByComparingTo("90.00");
        assertThat(kpis.getUnitsFinished()).isEqualByComparingTo("0");
        assertSplitAddsUp(kpis);
    }

    // --------------------------------------------------------------- vendedor

    private CustomerAccountEntryEntity lfEntry(long id, String type, LocalDate date, String amount, Long appliedTo) {
        return CustomerAccountEntryEntity.builder().id(id).customerId(7L).entryType(type).entryDate(date)
                .amount(new BigDecimal(amount)).appliedToEntryId(appliedTo).productionOrderId(type.equals("CHARGE") ? 100L + id : null)
                .vendorShipmentNumber("ENVP-" + id).status("ACTIVE").build();
    }

    private CustomerAccountService.LfLedgerEntry ledger(CustomerAccountEntryEntity entry, String kind) {
        Long document = entry.getAppliedToEntryId() != null ? entry.getAppliedToEntryId() : entry.getId();
        return new CustomerAccountService.LfLedgerEntry(entry, kind, document);
    }

    /**
     * Cartera LF: cargo de hoy 480 (4 billeteras a 100 + 80 de cajas) con 30 de envío y abono de 200; cargos de 100
     * (periodo anterior) y 200 (tendencia), pagados; un cargo OPC de otra cartera ajena (sin cartera) no es venta.
     */
    private void stubVendorData() {
        CustomerAccountEntryEntity today1 = lfEntry(1, "CHARGE", today, "480.00", null);
        CustomerAccountEntryEntity shipping1 = lfEntry(2, "CHARGE_ADJUSTMENT", today, "30.00", 1L);
        CustomerAccountEntryEntity payment1 = lfEntry(3, "PAYMENT", today, "200.00", 1L);
        CustomerAccountEntryEntity previous = lfEntry(4, "CHARGE", previousDay, "100.00", null);
        CustomerAccountEntryEntity previousPaid = lfEntry(5, "PAYMENT", previousDay, "100.00", 4L);
        CustomerAccountEntryEntity trend = lfEntry(6, "CHARGE", trendDay, "200.00", null);
        CustomerAccountEntryEntity trendPaid = lfEntry(7, "PAYMENT", trendDay, "200.00", 6L);
        CustomerAccountEntryEntity foreign = lfEntry(8, "CHARGE", today, "999.00", null);
        when(lfLedgerService.loadLfLedger()).thenReturn(List.of(
                ledger(today1, "OPV"), ledger(shipping1, "OPV"), ledger(payment1, "OPV"),
                ledger(previous, "OPV"), ledger(previousPaid, "OPV"),
                ledger(trend, "OPC"), ledger(trendPaid, "OPC"),
                ledger(foreign, null)));
        when(lfLedgerService.resolveEntryAppliedCredit(any())).thenAnswer(inv ->
                ((CustomerAccountEntryEntity) inv.getArgument(0)).getAmount());
        when(lfLedgerService.dispatchedProductLines(any())).thenAnswer(inv -> {
            CustomerAccountEntryEntity charge = inv.getArgument(0);
            if (charge.getId() != 1L) {
                return List.of();
            }
            return List.of(
                    new CustomerAccountService.DispatchedProductLine(1L, null, new BigDecimal("4"), new BigDecimal("400.00")),
                    new CustomerAccountService.DispatchedProductLine(90L, null, new BigDecimal("4"), new BigDecimal("80.00")));
        });
        when(productRepository.findAllById(anyCollection())).thenReturn(List.of(
                ProductEntity.builder().id(1L).code("BIL-01").name("Billetera").build(),
                ProductEntity.builder().id(90L).code("SUM-CAJA").name("Caja").build()));
        when(productionOrderRepository.findAllById(anyCollection())).thenReturn(List.of(
                ProductionOrderEntity.builder().id(101L).code("OPV-1").build()));
        when(customerRepository.findAllById(anyCollection())).thenReturn(List.of(
                CustomerEntity.builder().id(7L).name("Tienda Centro").build()));
    }

    @Test
    void vendorCountsDispatchChargesAndSplitsPackagingShippingAndProduct() {
        stubVendorData();

        SalesSourceDetailResponse result = vendorService.build(range);
        SourceKpis kpis = result.getKpis();

        // Cargo de hoy: 400 producto + 80 cajas, más 30 de envío ajustado al cargo.
        assertThat(kpis.getTotalAmount()).isEqualByComparingTo("510.00");
        assertThat(kpis.getProductAmount()).isEqualByComparingTo("400.00");
        assertThat(kpis.getPackagingAmount()).isEqualByComparingTo("80.00");
        assertThat(kpis.getShippingAmount()).isEqualByComparingTo("30.00");
        assertThat(kpis.getHistoricalAmount()).isEqualTo(new BigDecimal("0.00"));
        assertThat(kpis.getUnitsFinished()).isEqualByComparingTo("4");
        assertSplitAddsUp(kpis);
        assertThat(result.getTopProducts()).hasSize(1);
        assertThat(result.getTopProducts().get(0).getProductName()).isEqualTo("Billetera");
        assertThat(result.getTopProducts().get(0).getAmount()).isEqualByComparingTo("400.00");
        assertThat(result.getTopProductsByKind().get("OPV")).hasSize(1);
        assertThat(result.getTopProductsByKind().get("OPC")).isEmpty();
    }

    @Test
    void vendorComparesPreviousPeriodAndShowsWhatIsOwed() {
        stubVendorData();

        SalesSourceDetailResponse result = vendorService.build(range);

        assertThat(result.getKpis().getSalesCount()).isEqualTo(1);
        assertThat(result.getKpis().getPreviousTotalAmount()).isEqualByComparingTo("100.00");
        assertThat(result.getKpis().getGrowthPercent()).isEqualByComparingTo("410.0");
        assertThat(result.getKpis().getDailyAmount()).isEqualByComparingTo("510.00");
        assertThat(result.getBreakdowns()).containsOnlyKeys("byCustomer", "byOrderType", "byStatus");
        assertThat(result.getBreakdowns().get("byCustomer").get(0).getLabel()).isEqualTo("Tienda Centro");
        assertThat(result.getBreakdowns().get("byOrderType").get(0).getKey()).isEqualTo("OPV");
        assertThat(result.getBreakdowns().get("byOrderType").get(0).getLabel()).isEqualTo("OPV Fossiles");
        assertThat(result.getBreakdowns().get("byStatus").get(0).getLabel()).isEqualTo("Abonado");
        SalesSourceDetailResponse.SaleRow row = result.getRecentSales().get(0);
        assertThat(row.getReference()).isEqualTo("ENVP-1");
        assertThat(row.getProductLabel()).isEqualTo("OPV-1 · Billetera");
        assertThat(row.getParty()).isEqualTo("Tienda Centro");
        assertThat(row.getPendingAmount()).isEqualByComparingTo("310.00");
        assertThat(result.getMonthlyTrend()).hasSize(6);
        BigDecimal trendSum = result.getMonthlyTrend().stream()
                .map(SalesSourceDetailResponse.TrendPoint::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(trendSum).isEqualByComparingTo("810.00");
        assertThat(result.getDailySeries()).hasSize(10);

        // Deben hoy: 310 del cargo OPV más los 999 del cargo sin cartera LF en el saldo neto del cliente.
        SalesSourceDetailResponse.VendorReceivables receivables = result.getReceivables();
        assertThat(receivables.getBalanceDueOpv()).isEqualByComparingTo("310.00");
        assertThat(receivables.getBalanceDueOpc()).isEqualByComparingTo("0");
        assertThat(receivables.getBalanceDue()).isEqualByComparingTo("1309.00");
        assertThat(receivables.getCollectedAmount()).isEqualByComparingTo("200.00");
        assertThat(receivables.getPendingDocuments()).isEqualTo(1);
        assertThat(result.getCustomers()).hasSize(1);
        assertThat(result.getCustomers().get(0).getPurchasedOpv()).isEqualByComparingTo("510.00");
        assertThat(result.getCustomers().get(0).getBalanceDueOpv()).isEqualByComparingTo("310.00");
    }

    // ------------------------------------------------------------ consolidado

    @Test
    void consolidatedSumsSourcesAndKeepsMoneySplit() {
        stubKioskData();
        stubOnlineData();
        stubVendorData();
        SalesConsolidatedService consolidated =
                new SalesConsolidatedService(kioskService, onlineService, vendorService, cache);

        SalesConsolidatedResponse result = consolidated.build(
                range, kioskService.buildAll(range), onlineService.build(range), vendorService.build(range));
        SourceKpis totals = result.getTotals();

        assertThat(totals.getTotalAmount()).isEqualByComparingTo("1185.00");
        assertThat(totals.getPackagingAmount()).isEqualByComparingTo("180.00");
        assertThat(totals.getShippingAmount()).isEqualByComparingTo("55.00");
        assertThat(totals.getHistoricalAmount()).isEqualByComparingTo("0");
        assertThat(totals.getUnitsFinished()).isEqualByComparingTo("10");
        assertThat(totals.getSalesCount()).isEqualTo(5);
        assertThat(totals.getAvgTicket()).isEqualByComparingTo("237.00");
        assertSplitAddsUp(totals);
        assertThat(totals.getPreviousTotalAmount()).isEqualByComparingTo("350.00");
        assertThat(totals.getGrowthPercent()).isEqualByComparingTo("238.6");

        assertThat(result.getSources()).extracting(SalesConsolidatedResponse.SourceSummary::getChannel)
                .containsExactly("KIOSKO", "ONLINE", "VENDOR");
        BigDecimal shares = result.getSources().stream()
                .map(SalesConsolidatedResponse.SourceSummary::getSharePercent).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(shares).isBetween(new BigDecimal("99.8"), new BigDecimal("100.2"));
        result.getSources().forEach(s -> assertSplitAddsUp(s.getKpis()));

        assertThat(result.getMonthlyTrend()).hasSize(6);
        result.getMonthlyTrend().forEach(p -> assertThat(p.getTotal())
                .isEqualByComparingTo(p.getKiosko().add(p.getOnline()).add(p.getVendor())));
        assertThat(result.getDailySeries()).hasSize(10);
        BigDecimal dailySum = result.getDailySeries().stream()
                .map(SalesConsolidatedResponse.DailySourcePoint::getTotal).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(dailySum).isEqualByComparingTo(totals.getTotalAmount());
    }

    @Test
    void consolidatedSumsKioskHistoricalAndAverageTicketExcludesIt() {
        stubKioskData();
        stubOnlineData();
        stubVendorData();
        // Sitio histórico (sin location POS): 100 en el periodo actual y 20 en el anterior, sin tickets.
        when(kioskSiteRepository.findAllByExcludeFromReportsFalseOrderBySortOrderAscNameAsc()).thenReturn(List.of(
                KioskSalesTestFixtures.site(1L, "Kiosko Norte", 10L),
                KioskSalesTestFixtures.site(2L, "Kiosko Sur", 11L),
                KioskSalesTestFixtures.site(3L, "Majadas histórico", null)));
        KioskSalesTestFixtures.stubHist(histRepository, List.of(
                KioskSalesTestFixtures.hist(3L, today.minusDays(2), "100.00"),
                KioskSalesTestFixtures.hist(3L, previousDay, "20.00")));
        SalesConsolidatedService consolidated =
                new SalesConsolidatedService(kioskService, onlineService, vendorService, cache);

        SalesSourceDetailResponse kiosko = kioskService.buildAll(range);
        SalesConsolidatedResponse result = consolidated.build(
                range, kiosko, onlineService.build(range), vendorService.build(range));
        SourceKpis totals = result.getTotals();

        // 1185 de antes + 100 de histórico en el periodo actual.
        assertThat(totals.getTotalAmount()).isEqualByComparingTo("1285.00");
        assertThat(totals.getHistoricalAmount()).isEqualByComparingTo("100.00");
        assertThat(totals.getProductAmount()).isEqualByComparingTo("950.00");
        assertThat(totals.getPackagingAmount()).isEqualByComparingTo("180.00");
        assertThat(totals.getShippingAmount()).isEqualByComparingTo("55.00");
        assertSplitAddsUp(totals);
        // El histórico no tiene tickets y tampoco infla el ticket promedio: (total - histórico) / tickets.
        assertThat(totals.getSalesCount()).isEqualTo(5);
        assertThat(totals.getAvgTicket()).isEqualByComparingTo("237.00");
        // Periodo anterior: 350 + 20 de histórico; crecimiento (1285 - 370) / 370.
        assertThat(totals.getPreviousTotalAmount()).isEqualByComparingTo("370.00");
        assertThat(totals.getGrowthPercent()).isEqualByComparingTo("247.3");

        // La fuente KIOSKO del consolidado es exactamente la pestaña Kioskos (sin filtro de sitio).
        SourceKpis kioskKpis = result.getSources().get(0).getKpis();
        assertThat(kioskKpis).isEqualTo(kiosko.getKpis());
        assertThat(kioskKpis.getTotalAmount()).isEqualByComparingTo("500.00");
        assertThat(kioskKpis.getHistoricalAmount()).isEqualByComparingTo("100.00");
        assertSplitAddsUp(kioskKpis);
        // Online y vendedor devuelven historicalAmount = 0.00.
        assertThat(result.getSources().get(1).getKpis().getHistoricalAmount()).isEqualTo(new BigDecimal("0.00"));
        assertThat(result.getSources().get(2).getKpis().getHistoricalAmount()).isEqualTo(new BigDecimal("0.00"));

        for (int i = 0; i < kiosko.getMonthlyTrend().size(); i++) {
            assertThat(result.getMonthlyTrend().get(i).getKiosko())
                    .isEqualByComparingTo(kiosko.getMonthlyTrend().get(i).getAmount());
        }
        for (int i = 0; i < kiosko.getDailySeries().size(); i++) {
            assertThat(result.getDailySeries().get(i).getKiosko())
                    .isEqualByComparingTo(kiosko.getDailySeries().get(i).getAmount());
        }
        SalesConsolidatedResponse.DailySourcePoint histDay = result.getDailySeries().stream()
                .filter(p -> p.getDate().equals(today.minusDays(2))).findFirst().orElseThrow();
        assertThat(histDay.getKiosko()).isEqualByComparingTo("100.00");
        assertThat(histDay.getOnline()).isEqualByComparingTo("100.00");
    }

    // ----------------------------------------------------------------- común

    @Test
    void onlyTheKioskByKioskRowsCarryACategoryEveryOtherBreakdownLeavesItNull() throws Exception {
        stubKioskData();
        stubOnlineData();
        stubVendorData();
        KioskSiteEntity norte = KioskSalesTestFixtures.site(1L, "Kiosko Norte", 10L);
        norte.setSalesCategory("A");
        KioskSiteEntity sur = KioskSalesTestFixtures.site(2L, "Kiosko Sur", 11L);
        sur.setSalesCategory(" b ");
        when(kioskSiteRepository.findAllByExcludeFromReportsFalseOrderBySortOrderAscNameAsc())
                .thenReturn(List.of(norte, sur));

        SalesSourceDetailResponse kiosko = kioskService.build(range, null, null);

        // byKiosk (importe desc: Norte 300, Sur 100) lleva la categoría normalizada del sitio.
        assertThat(kiosko.getBreakdowns().get("byKiosk")).extracting(BreakdownRow::getLabel)
                .containsExactly("Kiosko Norte", "Kiosko Sur");
        assertThat(kiosko.getBreakdowns().get("byKiosk")).extracting(BreakdownRow::getCategory)
                .containsExactly("A", "B");
        assertThat(kiosko.getKioskOptions()).extracting(SalesSourceDetailResponse.KioskOption::getCategory)
                .containsExactly("A", "B");
        // El resto de los desgloses del canal y los de los demás canales dejan category en null.
        assertThat(kiosko.getBreakdowns().get("byPaymentMethod")).isNotEmpty()
                .noneMatch(row -> row.getCategory() != null);
        for (SalesSourceDetailResponse other : List.of(onlineService.build(range), vendorService.build(range))) {
            assertThat(other.getBreakdowns()).isNotEmpty();
            other.getBreakdowns().forEach((name, rows) -> assertThat(rows)
                    .as("desglose %s", name).isNotEmpty().noneMatch(row -> row.getCategory() != null));
        }
    }

    @Test
    void rejectsInvertedRange() {
        org.junit.jupiter.api.Assertions.assertThrows(
                com.fossiles.fossilescorebackend.application.exception.BusinessException.class,
                () -> kioskService.getDashboard(today, today.minusDays(1), null, null, false));
    }

    @Test
    void previousPeriodHasSameLengthRightBeforeStart() {
        DateRange previous = SalesDashboardSupport.previousPeriod(new DateRange(
                LocalDate.of(2026, 9, 10), LocalDate.of(2026, 9, 19)));

        assertThat(previous.from()).isEqualTo(LocalDate.of(2026, 8, 31));
        assertThat(previous.to()).isEqualTo(LocalDate.of(2026, 9, 9));
    }

    @Test
    void growthWithoutPreviousSalesIsHundredOrZero() {
        assertThat(SalesDashboardSupport.growthPercent(new BigDecimal("10"), BigDecimal.ZERO)).isEqualByComparingTo("100");
        assertThat(SalesDashboardSupport.growthPercent(BigDecimal.ZERO, BigDecimal.ZERO)).isEqualByComparingTo("0");
        assertThat(SalesDashboardSupport.growthPercent(new BigDecimal("50"), new BigDecimal("100"))).isEqualByComparingTo("-50.0");
    }

    /** Invariante de todos los canales: producto + empaque + envío + histórico (solo kioscos) == total. */
    private static void assertSplitAddsUp(SourceKpis kpis) {
        assertThat(kpis.getProductAmount().add(kpis.getPackagingAmount()).add(kpis.getShippingAmount())
                .add(kpis.getHistoricalAmount()))
                .isEqualByComparingTo(kpis.getTotalAmount());
    }
}
