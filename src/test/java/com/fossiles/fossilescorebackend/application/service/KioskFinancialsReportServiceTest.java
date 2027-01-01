package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.response.KioskFinancialsCompareResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskFinancialsCompletenessResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskFinancialsDailyMatrixResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskFinancialsPnlResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioskFinancialsSupervisorsResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.KioskSalesSourceResolver.SiteSales;
import com.fossiles.fossilescorebackend.application.service.costing.KioskCostOfSalesService;
import com.fossiles.fossilescorebackend.application.service.costing.KioskCostOfSalesService.DayCogs;
import com.fossiles.fossilescorebackend.application.util.KioskEffectiveGoals;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.*;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioskCostCategoryRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioskFixedCostRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioskPeriodConfigRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioskSiteRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
class KioskFinancialsReportServiceTest {

    @Mock
    private KioskFinancialsAccessGuard guard;
    @Mock
    private KioskSiteRepository siteRepository;
    @Mock
    private KioskCostCategoryRepository categoryRepository;
    @Mock
    private KioskFixedCostRepository fixedCostRepository;
    @Mock
    private KioskPeriodConfigRepository configRepository;
    @Mock
    private KioskSalesSourceResolver resolver;
    @Mock
    private KioskGoalModuleReader goalReader;
    @Mock
    private KioskSupervisorAssignmentReader supervisorReader;

    @Mock
    private KioskFinancialsSettingsService settingsService;

    @Mock
    private KioskCostOfSalesService costOfSalesService;

    @InjectMocks
    private KioskFinancialsReportService service;

    private KioskSiteEntity site1;
    private KioskSiteEntity site2;
    /** Metas del modulo Metas de kioscos por location y mes; vacio = el modulo no tiene metas. */
    private final Map<Long, Map<Integer, BigDecimal>> moduleGoals = new HashMap<>();

    @BeforeEach
    void setUp() {
        site1 = KioskSiteEntity.builder().id(1L).name("MIRAFLORES II").locationId(15L)
                .status("ACTIVE").sortOrder(1).build();
        site2 = KioskSiteEntity.builder().id(2L).name("MAJADAS 11").locationId(null)
                .status("CLOSED").sortOrder(2).build();
        lenient().when(siteRepository.findAllByOrderBySortOrderAscNameAsc()).thenReturn(List.of(site1, site2));
        lenient().when(siteRepository.findAllByExcludeFromReportsFalseOrderBySortOrderAscNameAsc()).thenReturn(List.of(site1, site2));
        lenient().when(categoryRepository.findByActiveTrueOrderBySortOrderAscCodeAsc()).thenReturn(List.of(
                KioskCostCategoryEntity.builder().code("ALQUILER").name("Alquiler").sortOrder(1).active(true).build(),
                KioskCostCategoryEntity.builder().code("LUZ").name("Luz").sortOrder(2).active(true).build()));
        lenient().when(resolver.goLiveEffective(any())).thenReturn(Map.of());
        lenient().when(goalReader.forYear(anyInt(), any())).thenAnswer(inv -> {
            Collection<KioskSiteEntity> sites = inv.getArgument(1);
            Map<Long, Long> locationBySite = new HashMap<>();
            for (KioskSiteEntity s : sites) {
                if (s.getLocationId() != null) {
                    locationBySite.put(s.getId(), s.getLocationId());
                }
            }
            return new KioskEffectiveGoals(locationBySite, moduleGoals);
        });
        lenient().when(siteRepository.findAll()).thenReturn(List.of(site1, site2));
    }

    // ------------------------------------------------------------------ helpers

    private static SiteSales sales(long siteId, LocalDate goLive, boolean pos, boolean hist, Object... dateAmountPairs) {
        TreeMap<LocalDate, BigDecimal> daily = new TreeMap<>();
        for (int i = 0; i < dateAmountPairs.length; i += 2) {
            daily.put(LocalDate.parse((String) dateAmountPairs[i]), new BigDecimal((String) dateAmountPairs[i + 1]));
        }
        return new SiteSales(siteId, goLive, daily, pos, hist);
    }

    private static KioskFixedCostEntity cost(long siteId, int year, int month, String code, String amount) {
        return KioskFixedCostEntity.builder().siteId(siteId).periodYear(year).periodMonth(month)
                .categoryCode(code).amount(new BigDecimal(amount)).build();
    }

    private static KioskPeriodConfigEntity config(long siteId, int year, int month, String goal, String pc, String sc,
                                                  String tc, String tx) {
        return KioskPeriodConfigEntity.builder().siteId(siteId).periodYear(year).periodMonth(month)
                .salesGoal(goal == null ? null : new BigDecimal(goal))
                .productCostPct(pc == null ? null : new BigDecimal(pc))
                .salesCommissionPct(sc == null ? null : new BigDecimal(sc))
                .cardCommissionPct(tc == null ? null : new BigDecimal(tc))
                .taxPct(tx == null ? null : new BigDecimal(tx)).source("MANUAL").build();
    }

    // ------------------------------------------------------------------ compare

    @Test
    void compareSamePeriodAlignsLeapDayAndProratesCosts() throws Exception {
        LocalDate goLive = LocalDate.parse("2028-02-10");
        lenient().when(resolver.goLiveEffective(any())).thenReturn(Map.of(1L, goLive));
        // 2028 es bisiesto (29 dias), 2027 no (28 dias)
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2028, 1, 1)), eq(LocalDate.of(2028, 2, 29)), any()))
                .thenReturn(Map.of(
                        1L, sales(1, goLive, true, true,
                                "2028-01-05", "9999.00",  // antes del go-live: fuera del periodo
                                "2028-02-10", "100.00",
                                "2028-02-29", "50.00"),
                        2L, sales(2, null, false, false)));
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2027, 1, 1)), eq(LocalDate.of(2027, 2, 28)), any()))
                .thenReturn(Map.of(
                        1L, sales(1, goLive, false, true,
                                "2027-02-09", "1000.00", // antes del periodo base: fuera
                                "2027-02-10", "80.00",
                                "2027-02-28", "40.00"),
                        2L, sales(2, null, false, false)));
        lenient().when(fixedCostRepository.findByPeriodYear(2028)).thenReturn(List.of(cost(1, 2028, 2, "ALQUILER", "2900.00")));
        lenient().when(fixedCostRepository.findByPeriodYear(2027)).thenReturn(List.of(cost(1, 2027, 2, "ALQUILER", "2800.00")));

        KioskFinancialsCompareResponse r = service.compare(2028, 2027, 1, 2, "SAME_PERIOD", null, LocalDate.of(2028, 9, 30));

        assertThat(r.getSites()).hasSize(1); // el sitio sin ventas en ninguno de los anios no aparece
        KioskFinancialsCompareResponse.SiteCompare s = r.getSites().get(0);
        assertThat(s.getPeriodFrom()).isEqualTo(LocalDate.of(2028, 2, 10));
        assertThat(s.getPeriodTo()).isEqualTo(LocalDate.of(2028, 2, 29));
        assertThat(s.getBasePeriodFrom()).isEqualTo(LocalDate.of(2027, 2, 10));
        assertThat(s.getBasePeriodTo()).isEqualTo(LocalDate.of(2027, 2, 28)); // 29-feb -> 28-feb
        assertThat(s.getSales()).isEqualByComparingTo("150.00");
        assertThat(s.getBaseSales()).isEqualByComparingTo("120.00");
        assertThat(s.getDelta()).isEqualByComparingTo("30.00");
        assertThat(s.getDeltaPct()).isEqualByComparingTo("0.2500");
        // Alquiler prorrateado por dias: 2900 * 20/29 = 2000 ; 2800 * 19/28 = 1900
        // + comisión fija de venta (sin metas definidas se aplica): 150 ÷ 1.12 × 4 % = 5.36 ; 120 ÷ 1.12 × 4 % = 4.29
        assertThat(s.getDifference()).isEqualByComparingTo("-1855.36");
        assertThat(s.getBaseDifference()).isEqualByComparingTo("-1784.29");
        assertThat(r.getTotals().getSales()).isEqualByComparingTo("150.00");
        assertThat(r.getMonthly()).hasSize(2);
        assertThat(r.getMonthly().get(1).getMonth()).isEqualTo(2);
        assertThat(r.getMonthly().get(1).getTotalCost()).isEqualByComparingTo("2005.36");
        assertThat(r.getMonthly().get(1).getBaseTotalCost()).isEqualByComparingTo("1904.29");
        assertThat(r.getMonthly().get(0).getSales()).isEqualByComparingTo("0");
    }

    @Test
    void compareSamePeriodIsCappedByYesterdayAndGoLive() throws Exception {
        LocalDate goLive = LocalDate.parse("2026-07-21");
        lenient().when(resolver.goLiveEffective(any())).thenReturn(Map.of(1L, goLive));
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2026, 1, 1)), eq(LocalDate.of(2026, 12, 31)), any()))
                .thenReturn(Map.of(1L, sales(1, goLive, true, false, "2026-07-21", "100.00", "2026-09-30", "50.00")));
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2025, 1, 1)), eq(LocalDate.of(2025, 12, 31)), any()))
                .thenReturn(Map.of(1L, sales(1, goLive, false, true,
                        "2025-07-20", "500.00", "2025-07-21", "60.00", "2025-09-30", "10.00", "2025-10-01", "700.00")));

        KioskFinancialsCompareResponse r = service.compare(2026, 2025, 1, 12, "SAME_PERIOD", "1", LocalDate.of(2026, 10, 1));

        KioskFinancialsCompareResponse.SiteCompare s = r.getSites().get(0);
        assertThat(s.getPeriodFrom()).isEqualTo(LocalDate.of(2026, 7, 21));
        assertThat(s.getPeriodTo()).isEqualTo(LocalDate.of(2026, 9, 30));
        assertThat(s.getBasePeriodFrom()).isEqualTo(LocalDate.of(2025, 7, 21));
        assertThat(s.getBasePeriodTo()).isEqualTo(LocalDate.of(2025, 9, 30));
        assertThat(s.getSales()).isEqualByComparingTo("150.00");
        assertThat(s.getBaseSales()).isEqualByComparingTo("70.00");
        assertThat(r.getAsOf()).isEqualTo(LocalDate.of(2026, 9, 30));
        assertThat(r.getMode()).isEqualTo("SAME_PERIOD");
    }

    @Test
    void compareLeavesOutSalesOfTodayBecauseTheDayHasNotClosed() throws Exception {
        LocalDate goLive = LocalDate.parse("2026-07-21");
        lenient().when(resolver.goLiveEffective(any())).thenReturn(Map.of(1L, goLive));
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2026, 10, 1)), eq(LocalDate.of(2026, 10, 31)), any()))
                .thenReturn(Map.of(1L, sales(1, goLive, true, false,
                        "2026-10-05", "100.00", "2026-10-06", "30.00", "2026-10-07", "9999.00")));
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2025, 10, 1)), eq(LocalDate.of(2025, 10, 31)), any()))
                .thenReturn(Map.of(1L, sales(1, goLive, false, true, "2025-10-05", "60.00", "2025-10-07", "500.00")));
        LocalDate today = LocalDate.of(2026, 10, 7);

        KioskFinancialsCompareResponse same = service.compare(2026, 2025, 10, 10, "SAME_PERIOD", "1", today);
        assertThat(same.getAsOf()).isEqualTo(LocalDate.of(2026, 10, 6));
        assertThat(same.getSites().get(0).getPeriodTo()).isEqualTo(LocalDate.of(2026, 10, 6));
        assertThat(same.getSites().get(0).getBasePeriodTo()).isEqualTo(LocalDate.of(2025, 10, 6));
        assertThat(same.getSites().get(0).getSales()).isEqualByComparingTo("130.00");
        assertThat(same.getSites().get(0).getBaseSales()).isEqualByComparingTo("60.00");

        KioskFinancialsCompareResponse full = service.compare(2026, 2025, 10, 10, "FULL_MONTH", "1", today);
        assertThat(full.getSites().get(0).getSales()).isEqualByComparingTo("130.00");   // sin las ventas parciales de hoy
        assertThat(full.getSites().get(0).getBaseSales()).isEqualByComparingTo("560.00"); // el anio base va completo
    }

    @Test
    void compareFullMonthUsesWholeMonths() throws Exception {
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2026, 3, 1)), eq(LocalDate.of(2026, 4, 30)), any()))
                .thenReturn(Map.of(1L, sales(1, null, false, true, "2026-03-10", "100.00")));
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2025, 3, 1)), eq(LocalDate.of(2025, 4, 30)), any()))
                .thenReturn(Map.of(1L, sales(1, null, false, true, "2025-04-30", "40.00")));

        KioskFinancialsCompareResponse r = service.compare(2026, 2025, 3, 4, "FULL_MONTH", "1", LocalDate.of(2026, 3, 15));

        KioskFinancialsCompareResponse.SiteCompare s = r.getSites().get(0);
        assertThat(s.getPeriodFrom()).isEqualTo(LocalDate.of(2026, 3, 1));
        assertThat(s.getPeriodTo()).isEqualTo(LocalDate.of(2026, 4, 30));
        assertThat(s.getBasePeriodTo()).isEqualTo(LocalDate.of(2025, 4, 30));
        assertThat(s.getSales()).isEqualByComparingTo("100.00");
        assertThat(s.getBaseSales()).isEqualByComparingTo("40.00");
    }

    @Test
    void compareDeltaPctIsNullWhenBaseIsZero() throws Exception {
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2026, 1, 1)), eq(LocalDate.of(2026, 1, 31)), any()))
                .thenReturn(Map.of(1L, sales(1, null, false, true, "2026-01-10", "100.00")));
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2025, 1, 1)), eq(LocalDate.of(2025, 1, 31)), any()))
                .thenReturn(Map.of(1L, sales(1, null, false, true)));

        KioskFinancialsCompareResponse r = service.compare(2026, 2025, 1, 1, "FULL_MONTH", "1", LocalDate.of(2026, 6, 1));

        assertThat(r.getSites().get(0).getDeltaPct()).isNull();
        assertThat(r.getTotals().getDeltaPct()).isNull();
    }

    @Test
    void compareCustomUsesExactDatesAndProratesCostsByDays() throws Exception {
        LocalDate from = LocalDate.of(2026, 10, 1);
        LocalDate to = LocalDate.of(2026, 10, 5);
        LocalDate baseFrom = LocalDate.of(2025, 10, 1);
        LocalDate baseTo = LocalDate.of(2025, 10, 5);
        lenient().when(resolver.resolve(any(), eq(from), eq(to), any()))
                .thenReturn(Map.of(1L, sales(1, null, true, false,
                        "2026-10-02", "100.00", "2026-10-05", "50.00", "2026-10-06", "9999.00")));
        lenient().when(resolver.resolve(any(), eq(baseFrom), eq(baseTo), any()))
                .thenReturn(Map.of(1L, sales(1, null, false, true, "2025-10-03", "80.00", "2025-10-04", "0.00")));
        lenient().when(fixedCostRepository.findByPeriodYear(2026)).thenReturn(List.of(cost(1, 2026, 10, "ALQUILER", "3100.00")));
        lenient().when(fixedCostRepository.findByPeriodYear(2025)).thenReturn(List.of(cost(1, 2025, 10, "ALQUILER", "3100.00")));

        KioskFinancialsCompareResponse r = service.compareCustom(from, to, baseFrom, baseTo, null, LocalDate.of(2026, 10, 6));

        assertThat(r.getMode()).isEqualTo("CUSTOM");
        assertThat(r.getFrom()).isEqualTo(from);
        assertThat(r.getBaseTo()).isEqualTo(baseTo);
        assertThat(r.getMonthly()).isEmpty();
        assertThat(r.getSites()).hasSize(1); // el sitio sin ventas en ninguno de los dos periodos no aparece
        KioskFinancialsCompareResponse.SiteCompare s = r.getSites().get(0);
        assertThat(s.getPeriodFrom()).isEqualTo(from);
        assertThat(s.getBasePeriodTo()).isEqualTo(baseTo);
        assertThat(s.getSales()).isEqualByComparingTo("150.00");   // el 6-oct queda fuera del rango
        assertThat(s.getBaseSales()).isEqualByComparingTo("80.00");
        assertThat(s.getDelta()).isEqualByComparingTo("70.00");
        assertThat(s.getDeltaPct()).isEqualByComparingTo("0.8750");
        // Alquiler: 3100 * 5/31 = 500 ; comisión fija de venta: 150 ÷ 1.12 × 4 % = 5.36 ; 80 ÷ 1.12 × 4 % = 2.86
        assertThat(s.getDifference()).isEqualByComparingTo("-355.36");
        assertThat(s.getBaseDifference()).isEqualByComparingTo("-422.86");

        assertThat(r.getDaily()).hasSize(5);
        assertThat(r.getDaily().get(1).getDate()).isEqualTo(LocalDate.of(2026, 10, 2));
        assertThat(r.getDaily().get(1).getBaseDate()).isEqualTo(LocalDate.of(2025, 10, 2));
        assertThat(r.getDaily().get(1).getSales()).isEqualByComparingTo("100.00");
        assertThat(r.getDaily().get(2).getBaseSales()).isEqualByComparingTo("80.00");
        assertThat(r.getDaily().get(4).getSales()).isEqualByComparingTo("50.00");
    }

    @Test
    void compareCustomAllowsRangesOfDifferentLengthAcrossMonths() throws Exception {
        LocalDate from = LocalDate.of(2026, 9, 28);
        LocalDate to = LocalDate.of(2026, 10, 3);          // 6 dias, dos meses
        LocalDate baseFrom = LocalDate.of(2026, 9, 1);
        LocalDate baseTo = LocalDate.of(2026, 9, 3);       // 3 dias, mismo anio
        lenient().when(resolver.resolve(any(), eq(from), eq(to), any()))
                .thenReturn(Map.of(1L, sales(1, null, true, false, "2026-09-28", "10.00", "2026-10-02", "20.00")));
        lenient().when(resolver.resolve(any(), eq(baseFrom), eq(baseTo), any()))
                .thenReturn(Map.of(1L, sales(1, null, true, false, "2026-09-01", "40.00")));

        KioskFinancialsCompareResponse r = service.compareCustom(from, to, baseFrom, baseTo, "1", LocalDate.of(2026, 10, 6));

        KioskFinancialsCompareResponse.SiteCompare s = r.getSites().get(0);
        assertThat(s.getSales()).isEqualByComparingTo("30.00");
        assertThat(s.getBaseSales()).isEqualByComparingTo("40.00");
        assertThat(r.getYear()).isEqualTo(2026);
        assertThat(r.getBaseYear()).isEqualTo(2026);
        assertThat(r.getDaily()).hasSize(6);
        assertThat(r.getDaily().get(0).getBaseSales()).isEqualByComparingTo("40.00");
        assertThat(r.getDaily().get(3).getBaseDate()).isNull();   // el periodo de comparación ya terminó
        assertThat(r.getDaily().get(3).getBaseSales()).isNull();
        assertThat(r.getDaily().get(5).getDate()).isEqualTo(LocalDate.of(2026, 10, 3));
    }

    @Test
    void compareCustomRejectsInvalidRanges() {
        LocalDate today = LocalDate.of(2026, 10, 6);
        LocalDate a = LocalDate.of(2026, 10, 1);
        LocalDate b = LocalDate.of(2025, 10, 1);
        assertThatThrownBy(() -> service.compareCustom(null, a, b, b, null, today))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.compareCustom(a, a.minusDays(1), b, b, null, today))
                .isInstanceOf(BusinessException.class).hasMessageContaining("inicial");
        assertThatThrownBy(() -> service.compareCustom(a, today, b, b, null, today)) // hoy aun no cierra
                .isInstanceOf(BusinessException.class).hasMessageContaining("después de ayer");
        assertThatThrownBy(() -> service.compareCustom(a, today.plusDays(1), b, b, null, today))
                .isInstanceOf(BusinessException.class).hasMessageContaining("después de ayer");
        assertThatThrownBy(() -> service.compareCustom(a, a, b, b.plusDays(366), null, today))
                .isInstanceOf(BusinessException.class).hasMessageContaining("366");
    }

    @Test
    void alignToBaseYearMapsLeapDay() {
        assertThat(KioskFinancialsReportService.alignToBaseYear(LocalDate.of(2028, 2, 29), 2027))
                .isEqualTo(LocalDate.of(2027, 2, 28));
        assertThat(KioskFinancialsReportService.alignToBaseYear(LocalDate.of(2027, 2, 28), 2028))
                .isEqualTo(LocalDate.of(2028, 2, 28));
        assertThat(KioskFinancialsReportService.alignToBaseYear(LocalDate.of(2026, 7, 21), 2025))
                .isEqualTo(LocalDate.of(2025, 7, 21));
    }

    @Test
    void compareRejectsInvalidMode() {
        assertThatThrownBy(() -> service.compare(2026, 2025, 1, 12, "WHATEVER", null, LocalDate.of(2026, 6, 1)))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.compare(2026, 2025, 5, 2, "SAME_PERIOD", null, LocalDate.of(2026, 6, 1)))
                .isInstanceOf(BusinessException.class);
    }

    // ------------------------------------------------------------------ completeness

    @Test
    void completenessRequiresAllCategoriesAndZeroCountsAsValue() throws Exception {
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2025, 1, 1)), eq(LocalDate.of(2025, 12, 31)), any()))
                .thenReturn(Map.of(
                        1L, sales(1, null, false, true, "2025-01-10", "0.00", "2025-03-05", "10.00"),
                        2L, sales(2, null, false, true)));
        lenient().when(fixedCostRepository.findByPeriodYear(2025)).thenReturn(List.of(
                cost(1, 2025, 1, "ALQUILER", "100.00"), cost(1, 2025, 1, "LUZ", "0.00"),
                cost(1, 2025, 2, "ALQUILER", "100.00")));
        lenient().when(configRepository.findByPeriodYear(2025)).thenReturn(List.of(
                config(1, 2025, 1, "5000", null, null, null, null),
                config(1, 2025, 2, null, "0.18", "0.04", "0.02", "0.025")));

        KioskFinancialsCompletenessResponse r = service.getCompleteness(2025);

        assertThat(r.getSites()).hasSize(1); // site2 esta cerrado y sin ningun dato
        KioskFinancialsCompletenessResponse.Site s = r.getSites().get(0);
        assertThat(s.getSiteId()).isEqualTo(1L);
        assertThat(s.getMonths()).hasSize(12);
        KioskFinancialsCompletenessResponse.Month jan = s.getMonths().get(0);
        assertThat(jan.getHasSales()).isTrue();  // fila con 0 cuenta como dato
        assertThat(jan.getHasCosts()).isTrue();  // 0 cuenta como valor
        assertThat(jan.getHasGoal()).isTrue();
        KioskFinancialsCompletenessResponse.Month feb = s.getMonths().get(1);
        assertThat(feb.getHasSales()).isFalse();
        assertThat(feb.getHasCosts()).isFalse(); // falta LUZ
        assertThat(feb.getHasGoal()).isFalse();  // config sin meta
        assertThat(s.getMonths().get(2).getHasSales()).isTrue();
        assertThat(s.getMonths().get(3).getHasCosts()).isFalse();
    }

    @Test
    void completenessKeepsClosedSiteThatHasData() throws Exception {
        lenient().when(resolver.resolve(any(), any(), any(), any())).thenReturn(Map.of(
                1L, sales(1, null, false, true), 2L, sales(2, null, false, true, "2025-02-02", "5.00")));

        KioskFinancialsCompletenessResponse r = service.getCompleteness(2025);

        assertThat(r.getSites()).extracting(KioskFinancialsCompletenessResponse.Site::getSiteId)
                .containsExactly(1L, 2L);
    }

    @Test
    void pnlBreakEvenCanBeMeasuredWithTheFlat27PercentWithoutChangingProfit() throws Exception {
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2025, 1, 1)), eq(LocalDate.of(2025, 1, 31)), any()))
                .thenReturn(Map.of(1L, sales(1, null, false, true, "2025-01-02", "60000.00"),
                        2L, sales(2, null, false, true, "2025-01-02", "1000.00")));
        lenient().when(configRepository.findByPeriodYear(2025)).thenReturn(List.of(
                config(1, 2025, 1, "130000", "0.18", "0", "0.0287", "0.025")));
        lenient().when(fixedCostRepository.findByPeriodYear(2025)).thenReturn(List.of(cost(1, 2025, 1, "ALQUILER", "14600.00")));

        KioskFinancialsPnlResponse real = service.getPnl(2025, 1, null);
        lenient().when(settingsService.breakEvenMode()).thenReturn("FLAT");
        KioskFinancialsPnlResponse flat = service.getPnl(2025, 1, null); // el método sale de la configuración
        KioskFinancialsPnlResponse flatExplicit = service.getPnl(2025, 1, null, "flat");
        assertThat(flatExplicit.getSites().get(0).getBreakEven()).isEqualByComparingTo(flat.getSites().get(0).getBreakEven());

        assertThat(real.getBreakEvenMode()).isEqualTo("RATES");
        assertThat(flat.getBreakEvenMode()).isEqualTo("FLAT");
        KioskFinancialsPnlResponse.SitePnl r1 = real.getSites().get(0);
        KioskFinancialsPnlResponse.SitePnl f1 = flat.getSites().get(0);
        assertThat(r1.getBreakEven()).isEqualByComparingTo("20101.89"); // 14600 / (1 - 0.2737): 18 % + 4 % fijo + 2.87 % + 2.5 %
        assertThat(f1.getBreakEven()).isEqualByComparingTo("20000.00"); // 14600 / 0.73
        assertThat(f1.getDifference()).isEqualByComparingTo(r1.getDifference());
        assertThatThrownBy(() -> service.getPnl(2025, 1, null, "otro")).isInstanceOf(BusinessException.class);
    }

    /**
     * Con costos guardados, el costo del producto = costo real de lo vendido en POS + % solo sobre lo no cubierto
     * (aquí: 1,000 de ventas, 800 cubiertas con costo real 100; 200 × 18 % = 36 estimado).
     */
    @Test
    void pnlUsesRealCostOfSalesAndEstimatesOnlyTheUncoveredPart() throws Exception {
        LocalDate goLive = LocalDate.parse("2026-10-01");
        lenient().when(resolver.goLiveEffective(any())).thenReturn(Map.of(1L, goLive));
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2026, 10, 1)), eq(LocalDate.of(2026, 10, 31)), any()))
                .thenReturn(Map.of(1L, sales(1, goLive, true, false, "2026-10-02", "1000.00"),
                        2L, sales(2, null, false, false)));
        lenient().when(configRepository.findByPeriodYear(2026)).thenReturn(List.of(
                config(1, 2026, 10, null, "0.18", "0", "0", "0")));
        TreeMap<LocalDate, DayCogs> days = new TreeMap<>();
        days.put(LocalDate.of(2026, 10, 2), new DayCogs(new BigDecimal("100.00"), new BigDecimal("800.00"),
                new BigDecimal("5"), BigDecimal.ONE));
        lenient().when(costOfSalesService.daily(any(), any(), any(), any())).thenReturn(Map.of(1L, days));

        KioskFinancialsPnlResponse r = service.getPnl(2026, 10, null);

        KioskFinancialsPnlResponse.Variable v = r.getSites().get(0).getVariable();
        assertThat(v.getProductCostReal()).isEqualByComparingTo("100.00");
        assertThat(v.getProductCostEstimated()).isEqualByComparingTo("36.00");
        assertThat(v.getProductCost()).isEqualByComparingTo("136.00");
        assertThat(v.getProductCostPct()).isEqualByComparingTo("0.1360");
    }

    /** Un sitio externo (p. ej. Entrecueros Pueblito) no sale en ningún reporte aunque tenga ventas. */
    @Test
    void excludedSitesNeverAppearInAnyReport() throws Exception {
        site2.setExcludeFromReports(true);
        lenient().when(siteRepository.findAllByExcludeFromReportsFalseOrderBySortOrderAscNameAsc())
                .thenReturn(List.of(site1));
        lenient().when(resolver.resolve(any(), any(), any(), any())).thenReturn(Map.of(
                1L, sales(1, null, false, true, "2025-01-02", "100.00"),
                2L, sales(2, null, false, true, "2025-01-02", "999.00")));

        assertThat(service.getCompleteness(2025).getSites())
                .extracting(KioskFinancialsCompletenessResponse.Site::getSiteId).containsExactly(1L);
        assertThat(service.getPnl(2025, 1, null).getSites())
                .extracting(KioskFinancialsPnlResponse.SitePnl::getSiteId).containsExactly(1L);
        assertThat(service.getPnl(2025, 1, null).getTotals().getSales()).isEqualByComparingTo("100.00");
        // pedirlo explícitamente por id tampoco lo trae
        assertThatThrownBy(() -> service.getPnl(2025, 1, "2")).isInstanceOf(BusinessException.class);
    }

    @Test
    void supervisorsListTheirSitesAndTheKiosksWithoutSupervisor() throws Exception {
        KioskSiteEntity site3 = KioskSiteEntity.builder().id(3L).name("PERI").locationId(17L).sortOrder(3).build();
        KioskSiteEntity pueblito = KioskSiteEntity.builder().id(4L).name("ENTRECUEROS PUEBLITO").locationId(18L)
                .sortOrder(4).excludeFromReports(true).build();
        lenient().when(siteRepository.findAllByExcludeFromReportsFalseOrderBySortOrderAscNameAsc())
                .thenReturn(List.of(site1, site2, site3));
        lenient().when(supervisorReader.supervisors()).thenReturn(List.of(
                new KioskSupervisorAssignmentReader.Supervisor(7L, "Ana", new java.util.LinkedHashSet<>(List.of(15L, 18L))),
                new KioskSupervisorAssignmentReader.Supervisor(8L, "Sin kioscos visibles",
                        new java.util.LinkedHashSet<>(List.of(18L)))));

        KioskFinancialsSupervisorsResponse r = service.getSupervisors();

        // Pueblito (externo) no aparece; la supervisora sin kioscos visibles se omite; MAJADAS (histórico, sin POS) no cuenta
        assertThat(r.getSupervisors()).hasSize(1);
        assertThat(r.getSupervisors().get(0).getName()).isEqualTo("Ana");
        assertThat(r.getSupervisors().get(0).getSiteIds()).containsExactly(1L);
        assertThat(r.getUnassignedSiteIds()).containsExactly(3L);
        assertThat(pueblito.getExcludeFromReports()).isTrue();
    }

    // ------------------------------------------------------------------ P&L

    @Test
    void pnlMonthAppliesFormulasAndParticipation() throws Exception {
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2025, 1, 1)), eq(LocalDate.of(2025, 1, 31)), any()))
                .thenReturn(Map.of(
                        1L, sales(1, null, false, true, "2025-01-02", "60000.00", "2025-01-03", "14038.80"),
                        2L, sales(2, null, false, true, "2025-01-02", "25961.20")));
        lenient().when(configRepository.findByPeriodYear(2025)).thenReturn(List.of(
                config(1, 2025, 1, "130000", "0.18", "0.04", "0.025", "0.025")));
        lenient().when(fixedCostRepository.findByPeriodYear(2025)).thenReturn(List.of(
                cost(1, 2025, 1, "ALQUILER", "14674.89"), cost(1, 2025, 1, "LUZ", "0.00")));

        KioskFinancialsPnlResponse r = service.getPnl(2025, 1, null);

        assertThat(r.getSites()).hasSize(2);
        KioskFinancialsPnlResponse.SitePnl s1 = r.getSites().get(0);
        assertThat(s1.getSales()).isEqualByComparingTo("74038.80");
        assertThat(s1.getVariable().getProductCost()).isEqualByComparingTo("13326.98");
        assertThat(s1.getVariable().getSalesCommission()).isEqualByComparingTo("2644.24");
        assertThat(s1.getFixed().getTotal()).isEqualByComparingTo("14674.89");
        assertThat(s1.getFixed().getByCategory()).containsKeys("ALQUILER", "LUZ");
        assertThat(s1.getTotalCost()).isEqualByComparingTo("34348.06");
        assertThat(s1.getDifference()).isEqualByComparingTo("39690.74");
        assertThat(s1.getBreakEven()).isEqualByComparingTo("20102.59"); // 14674.89 / 0.73
        assertThat(s1.getBreakEvenDaily()).isEqualByComparingTo("648.47"); // dias reales: 31
        assertThat(s1.getGoalPct()).isEqualByComparingTo("0.5695");
        assertThat(s1.getParticipationPct()).isEqualByComparingTo("0.7404");
        assertThat(s1.getDaysWithSales()).isEqualTo(2);
        assertThat(s1.getSource()).isEqualTo("HIST");
        assertThat(s1.getComplete()).isTrue();
        assertThat(s1.getByMonth()).isNull();

        KioskFinancialsPnlResponse.SitePnl s2 = r.getSites().get(1);
        assertThat(s2.getComplete()).isFalse(); // sin configuracion
        // sin configuración solo corre la comisión de venta, que es fija (4 %): 25961.20 ÷ 1.12 × 4 %
        assertThat(s2.getTotalCost()).isEqualByComparingTo("927.19");
        assertThat(r.getTotals().getSales()).isEqualByComparingTo("100000.00");
        assertThat(r.getTotals().getDaysWithSales()).isEqualTo(2);
    }

    @Test
    void pnlYearSumsOnlyMonthsWithSalesAndReportsByMonth() throws Exception {
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2025, 1, 1)), eq(LocalDate.of(2025, 12, 31)), any()))
                .thenReturn(Map.of(
                        1L, sales(1, null, false, true, "2025-01-10", "1000.00", "2025-03-10", "2000.00"),
                        2L, sales(2, null, false, true)));
        lenient().when(configRepository.findByPeriodYear(2025)).thenReturn(List.of(
                config(1, 2025, 1, "1500", "0", "0", "0", "0"),
                config(1, 2025, 2, "1500", "0", "0", "0", "0"),
                config(1, 2025, 3, "1500", "0", "0", "0", "0")));
        lenient().when(fixedCostRepository.findByPeriodYear(2025)).thenReturn(List.of(
                cost(1, 2025, 1, "ALQUILER", "100.00"), cost(1, 2025, 2, "ALQUILER", "100.00"),
                cost(1, 2025, 3, "ALQUILER", "300.00")));

        KioskFinancialsPnlResponse r = service.getPnl(2025, null, "1");

        assertThat(r.getMonth()).isNull();
        KioskFinancialsPnlResponse.SitePnl s = r.getSites().get(0);
        assertThat(s.getSales()).isEqualByComparingTo("3000.00");
        assertThat(s.getFixed().getTotal()).isEqualByComparingTo("400.00"); // febrero (sin ventas) no cuenta
        assertThat(s.getGoal()).isEqualByComparingTo("3000.00");
        assertThat(s.getByMonth()).extracting(KioskFinancialsPnlResponse.MonthLine::getMonth).containsExactly(1, 3);
        // con la comisión fija de venta (4 % de ventas ÷ 1.12): enero 1000-100-35.71, marzo 2000-300-71.43
        assertThat(s.getByMonth().get(0).getDifference()).isEqualByComparingTo("864.29");
        assertThat(s.getByMonth().get(1).getDifference()).isEqualByComparingTo("1628.57");
        assertThat(s.getMargin()).isEqualByComparingTo("0.8310");
        assertThat(s.getBreakEven()).isEqualByComparingTo("416.67"); // 100 / 0.96 + 300 / 0.96
        assertThat(s.getBreakEvenDaily()).isEqualByComparingTo("6.72"); // 416.67 / (31 + 31) dias de los meses con ventas
    }

    // ------------------------------------------------------------------ daily matrix

    @Test
    void dailyMatrixDistinguishesMissingFromZeroAndAccumulates() throws Exception {
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2025, 2, 1)), eq(LocalDate.of(2025, 2, 28)), any()))
                .thenReturn(Map.of(
                        1L, sales(1, null, false, true, "2025-02-02", "100.00", "2025-02-03", "0.00"),
                        2L, sales(2, null, false, true, "2025-02-02", "50.50")));

        KioskFinancialsDailyMatrixResponse r = service.getDailyMatrix(2025, 2, null);

        assertThat(r.getSites()).hasSize(2);
        assertThat(r.getDays()).hasSize(28);
        KioskFinancialsDailyMatrixResponse.Day d1 = r.getDays().get(0);
        assertThat(d1.getValues().get(1L)).isNull();
        assertThat(d1.getTotal()).isEqualByComparingTo("0");
        KioskFinancialsDailyMatrixResponse.Day d2 = r.getDays().get(1);
        assertThat(d2.getValues().get(1L)).isEqualByComparingTo("100.00");
        assertThat(d2.getValues().get(2L)).isEqualByComparingTo("50.50");
        assertThat(d2.getTotal()).isEqualByComparingTo("150.50");
        KioskFinancialsDailyMatrixResponse.Day d3 = r.getDays().get(2);
        assertThat(d3.getValues().get(1L)).isNotNull();
        assertThat(d3.getValues().get(1L)).isEqualByComparingTo("0");
        assertThat(d3.getValues().get(2L)).isNull();
        assertThat(d3.getCumulative()).isEqualByComparingTo("150.50");
        assertThat(r.getSiteTotals().get(1L)).isEqualByComparingTo("100.00");
        assertThat(r.getGrandTotal()).isEqualByComparingTo("150.50");
    }

    @Test
    void dailyMatrixHidesTodaysPartialSales() throws Exception {
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2026, 10, 1)), eq(LocalDate.of(2026, 10, 31)), any()))
                .thenReturn(Map.of(1L, sales(1, null, true, false, "2026-10-05", "100.00", "2026-10-06", "30.00")));

        KioskFinancialsDailyMatrixResponse r = service.getDailyMatrix(2026, 10, "1", LocalDate.of(2026, 10, 6));

        assertThat(r.getDays().get(4).getValues().get(1L)).isEqualByComparingTo("100.00");
        assertThat(r.getDays().get(5).getValues().get(1L)).isNull(); // 6-oct = hoy, aun no cierra
        assertThat(r.getGrandTotal()).isEqualByComparingTo("100.00");
    }

    @Test
    void rejectsInvalidSiteIdsAndMonths() {
        assertThatThrownBy(() -> service.getPnl(2025, 13, null)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.getPnl(2025, 1, "abc")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.getPnl(2025, 1, "99")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.getDailyMatrix(2025, null, null)).isInstanceOf(BusinessException.class);
    }

    // ------------------------------------------------------------------ metas: fuente = modulo Metas de kioscos

    @Test
    void pnlTakesGoalFromGoalsModuleOverFinancialsConfig() throws Exception {
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2026, 9, 1)), eq(LocalDate.of(2026, 9, 30)), any()))
                .thenReturn(Map.of(1L, sales(1, null, true, false, "2026-09-10", "78472.30")));
        // Finanzas tiene 100000 (respaldo); el modulo de metas tiene 130000 para la location 15 en septiembre
        lenient().when(configRepository.findByPeriodYear(2026)).thenReturn(List.of(
                config(1, 2026, 9, "100000", "0.18", "0.04", "0.025", "0.025")));
        moduleGoals.put(15L, Map.of(9, new BigDecimal("130000")));

        KioskFinancialsPnlResponse r = service.getPnl(2026, 9, "1");

        KioskFinancialsPnlResponse.SitePnl s = r.getSites().get(0);
        assertThat(s.getGoal()).isEqualByComparingTo("130000");
        assertThat(s.getGoalPct()).isEqualByComparingTo("0.6036"); // 78472.30 / 130000
    }

    @Test
    void pnlSeesGoalFromGoalsModuleEvenWithoutAnyFinancialsConfig() throws Exception {
        // Caso reportado: la meta existe en Metas de kioscos pero Finanzas no tiene fila de configuracion
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2026, 9, 1)), eq(LocalDate.of(2026, 9, 30)), any()))
                .thenReturn(Map.of(1L, sales(1, null, true, false, "2026-09-10", "78472.30")));
        lenient().when(configRepository.findByPeriodYear(2026)).thenReturn(List.of());
        moduleGoals.put(15L, Map.of(9, new BigDecimal("130000")));

        KioskFinancialsPnlResponse.SitePnl s = service.getPnl(2026, 9, "1").getSites().get(0);

        assertThat(s.getGoal()).isEqualByComparingTo("130000");
        assertThat(s.getGoalPct()).isNotNull();
    }

    @Test
    void pnlFallsBackToFinancialsGoalWhenGoalsModuleHasNone() throws Exception {
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2025, 1, 1)), eq(LocalDate.of(2025, 1, 31)), any()))
                .thenReturn(Map.of(1L, sales(1, null, false, true, "2025-01-02", "60000.00")));
        lenient().when(configRepository.findByPeriodYear(2025)).thenReturn(List.of(
                config(1, 2025, 1, "130000", "0.18", "0.04", "0.025", "0.025")));
        // el modulo de metas tiene septiembre pero no enero
        moduleGoals.put(15L, Map.of(9, new BigDecimal("999")));

        assertThat(service.getPnl(2025, 1, "1").getSites().get(0).getGoal()).isEqualByComparingTo("130000");
    }

    @Test
    void historicalSiteWithoutLocationNeverUsesGoalsModule() throws Exception {
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2025, 1, 1)), eq(LocalDate.of(2025, 1, 31)), any()))
                .thenReturn(Map.of(2L, sales(2, null, false, true, "2025-01-02", "1000.00")));
        lenient().when(configRepository.findByPeriodYear(2025)).thenReturn(List.of(
                config(2, 2025, 1, "5000", "0.18", "0.04", "0.025", "0.025")));
        moduleGoals.put(2L, Map.of(1, new BigDecimal("777"))); // id de sitio no es id de location: se ignora

        assertThat(service.getPnl(2025, 1, "2").getSites().get(0).getGoal()).isEqualByComparingTo("5000");
    }

    @Test
    void completenessCountsGoalFromGoalsModule() throws Exception {
        lenient().when(resolver.resolve(any(), eq(LocalDate.of(2026, 1, 1)), eq(LocalDate.of(2026, 12, 31)), any()))
                .thenReturn(Map.of(1L, sales(1, null, true, false, "2026-09-10", "10.00"),
                        2L, sales(2, null, false, false)));
        lenient().when(fixedCostRepository.findByPeriodYear(2026)).thenReturn(List.of());
        lenient().when(configRepository.findByPeriodYear(2026)).thenReturn(List.of());
        moduleGoals.put(15L, Map.of(9, new BigDecimal("130000")));

        KioskFinancialsCompletenessResponse.Site s = service.getCompleteness(2026).getSites().get(0);

        assertThat(s.getMonths().get(8).getHasGoal()).isTrue();   // septiembre: viene del modulo de metas
        assertThat(s.getMonths().get(7).getHasGoal()).isFalse();  // agosto: nadie la tiene
    }

    // ------------------------------------------------------------------ comision de venta: regla por anio

    private BigDecimal commissionOf(int year, String goal, String sales) throws Exception {
        LocalDate first = LocalDate.of(year, 9, 1);
        lenient().when(resolver.resolve(any(), eq(first), eq(LocalDate.of(year, 9, 30)), any()))
                .thenReturn(Map.of(1L, sales(1, null, true, false, year + "-09-10", sales)));
        lenient().when(configRepository.findByPeriodYear(year)).thenReturn(List.of(
                config(1, year, 9, null, "0.18", "0.04", "0.025", "0.025")));
        moduleGoals.put(15L, Map.of(9, new BigDecimal(goal)));
        return service.getPnl(year, 9, "1").getSites().get(0).getVariable().getSalesCommission();
    }

    @Test
    void year2026ChargesCommissionOnSalesWithoutIvaOnlyFromSeventyPercentOfGoal() throws Exception {
        // 100,000 de ventas sobre meta 130,000 (76.9 %): (100,000 / 1.12) x 4 %
        assertThat(commissionOf(2026, "130000", "100000.00")).isEqualByComparingTo("3571.43");
    }

    @Test
    void year2026ChargesNoCommissionUnderSeventyPercentOfGoal() throws Exception {
        // 78,472.30 sobre meta 130,000 = 60.4 %: no llega al 70 %
        assertThat(commissionOf(2026, "130000", "78472.30")).isEqualByComparingTo("0.00");
    }

    @Test
    void year2025KeepsTheOriginalExcelRuleNetOfIvaWithoutCondition() throws Exception {
        // mismas ventas y meta que arriba, pero 2025: (78,472.30 / 1.12) x 4 % aunque no llegue al 70 %
        assertThat(commissionOf(2025, "130000", "78472.30")).isEqualByComparingTo("2802.58");
    }

    // ------------------------------------------------------------------ bono por meta en el P&L (desde sept-2026)

    private BigDecimal bonusOf(int year, int month, String goal, String sales) throws Exception {
        LocalDate first = LocalDate.of(year, month, 1);
        lenient().when(resolver.resolve(any(), eq(first), eq(first.withDayOfMonth(first.lengthOfMonth())), any()))
                .thenReturn(Map.of(1L, sales(1, null, true, false, year + "-" + String.format("%02d", month) + "-10", sales)));
        lenient().when(configRepository.findByPeriodYear(year)).thenReturn(List.of(
                config(1, year, month, null, "0.18", "0.04", "0.025", "0.025")));
        moduleGoals.put(15L, Map.of(month, new BigDecimal(goal)));
        return service.getPnl(year, month, "1").getSites().get(0).getVariable().getBonus();
    }

    @Test
    void septemberPnlIncludesTheGoalBonusAsPartOfVariableCosts() throws Exception {
        // meta 120,000: 84,226.40 (70.2 %) no llega a 90 %  -> sin bono
        assertThat(bonusOf(2026, 9, "120000", "84226.40")).isEqualByComparingTo("0.00");
        // 110,000 / 120,000 = 91.7 % -> Q500
        assertThat(bonusOf(2026, 9, "120000", "110000.00")).isEqualByComparingTo("500.00");
        // 125,000 / 120,000 = 104 % -> Q800
        assertThat(bonusOf(2026, 9, "120000", "125000.00")).isEqualByComparingTo("800.00");
    }

    @Test
    void bonusIsAddedToTotalVariableAndTotalCost() throws Exception {
        bonusOf(2026, 9, "120000", "125000.00");

        KioskFinancialsPnlResponse.SitePnl s = service.getPnl(2026, 9, "1").getSites().get(0);

        // variable = 125000 x (18 % + 2.5 % + 2.5 %) + (125000 / 1.12) x 4 % + 800 bono
        assertThat(s.getVariable().getTotal()).isEqualByComparingTo("34014.29"); // 28750 + 4464.29 + 800
    }

    @Test
    void noBonusBeforeSeptember2026EvenIfTheGoalIsMet() throws Exception {
        assertThat(bonusOf(2026, 8, "100000", "150000.00")).isEqualByComparingTo("0.00");
        assertThat(bonusOf(2025, 12, "100000", "150000.00")).isEqualByComparingTo("0.00");
    }
}
