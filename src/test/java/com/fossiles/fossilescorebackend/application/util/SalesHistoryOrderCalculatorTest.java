package com.fossiles.fossilescorebackend.application.util;

import com.fossiles.fossilescorebackend.application.util.SalesHistoryOrderCalculator.Input;
import com.fossiles.fossilescorebackend.application.util.SalesHistoryOrderCalculator.Options;
import com.fossiles.fossilescorebackend.application.util.SalesHistoryOrderCalculator.Plan;
import com.fossiles.fossilescorebackend.application.util.SalesHistoryOrderCalculator.Trend;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class SalesHistoryOrderCalculatorTest {

    private static final Options DEFAULT = new Options(BigDecimal.ZERO, BigDecimal.ONE, false, true);

    @Test
    void suggestsHistoryMinusEverythingAlreadyAvailable() {
        Plan plan = SalesHistoryOrderCalculator.plan(new Input(100, new BigDecimal("90"), 20, 30, 10), DEFAULT);
        assertEquals(100, plan.demand());
        assertEquals(60, plan.available());
        assertEquals(40, plan.suggested());
        assertEquals("HISTORIAL", plan.basis());
        assertEquals(Trend.IGUAL, plan.trend());
    }

    @Test
    void growthRoundsUpAndKioskStockCanBeLeftOut() {
        Plan plan = SalesHistoryOrderCalculator.plan(new Input(33, BigDecimal.ZERO, 5, 50, 0),
                new Options(new BigDecimal("10"), null, false, false));
        assertEquals(37, plan.demand());
        assertEquals(5, plan.available());
        assertEquals(32, plan.suggested());
        assertEquals(Trend.SIN_VENTA_RECIENTE, plan.trend());
    }

    @Test
    void neverSuggestsNegativeWhenStockCoversTheMonth() {
        Plan plan = SalesHistoryOrderCalculator.plan(new Input(10, new BigDecimal("4"), 40, 0, 0), DEFAULT);
        assertEquals(0, plan.suggested());
        assertEquals(Trend.BAJA, plan.trend());
    }

    @Test
    void recentSalesOnlyCountWhenAsked() {
        Input newProduct = new Input(0, new BigDecimal("24.5"), 0, 0, 0);
        assertEquals(0, SalesHistoryOrderCalculator.plan(newProduct, DEFAULT).suggested());
        Plan withRecent = SalesHistoryOrderCalculator.plan(newProduct, new Options(BigDecimal.ZERO, BigDecimal.ONE, true, true));
        assertEquals(25, withRecent.suggested());
        assertEquals("RECIENTE", withRecent.basis());
        assertEquals(Trend.NUEVO, withRecent.trend());
    }

    @Test
    void coverageKeepsExtraMonthsOfStock() {
        // 20 vendidos, cubrir 2 meses = 40; hay 25 entre bodega, kioscos y producción
        Plan plan = SalesHistoryOrderCalculator.plan(new Input(20, new BigDecimal("20"), 5, 15, 5),
                new Options(BigDecimal.ZERO, new BigDecimal("2"), false, true));
        assertEquals(40, plan.demand());
        assertEquals(15, plan.suggested());
    }

    @Test
    void abcSplitsByAccumulatedShare() {
        // 100 unidades: 50 (0%→A), 30 (50%→A), 15 (80%→B), 5 (95%→C), 0 → C
        assertArrayEquals(new String[]{"B", "A", "C", "A", "C"},
                SalesHistoryOrderCalculator.abc(List.of(15, 50, 5, 30, 0)));
    }

    @Test
    void monthlyRateScalesTheWindow() {
        assertEquals(new BigDecimal("30.00"), SalesHistoryOrderCalculator.toMonthly(new BigDecimal("60"), 60));
    }
}
