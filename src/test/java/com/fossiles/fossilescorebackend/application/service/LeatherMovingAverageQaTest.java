package com.fossiles.fossilescorebackend.application.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Formula gaps not covered by {@link LeatherMovingAverageTest}: chained 6-decimal receipts
 * and the exact weighted identity at scale 6.
 */
class LeatherMovingAverageQaTest {

    private static BigDecimal d(String value) {
        return new BigDecimal(value);
    }

    @Test
    void chainedReceiptsKeepSixDecimalHalfUp() {
        BigDecimal first = LeatherMovingAverage.next(BigDecimal.ZERO, null, d("10"), d("10.123456"));
        assertThat(first).isEqualByComparingTo("10.123456");

        BigDecimal second = LeatherMovingAverage.next(d("10"), first, d("5"), d("20.654321"));
        // (10*10.123456 + 5*20.654321) / 15 = 13.633744333... → 13.633744
        assertThat(second).isEqualByComparingTo("13.633744");

        BigDecimal third = LeatherMovingAverage.next(d("15"), second, d("3"), d("1.000001"));
        // (15*13.633744 + 3*1.000001) / 18 = 11.528120166... → 11.528120
        assertThat(third).isEqualByComparingTo("11.528120");
        assertThat(third.scale()).isEqualTo(6);
    }

    @Test
    void repeatingDivisionRoundsHalfUpNotDown() {
        // (2*1.000000 + 1*1.000002) / 3 = 1.000000666... → 1.000001
        assertThat(LeatherMovingAverage.next(d("2"), d("1.000000"), d("1"), d("1.000002")))
                .isEqualByComparingTo("1.000001");
        // (1*0.000001 + 1*0.000002) / 2 = 0.0000015 → 0.000002
        assertThat(LeatherMovingAverage.next(d("1"), d("0.000001"), d("1"), d("0.000002")))
                .isEqualByComparingTo("0.000002");
    }
}
