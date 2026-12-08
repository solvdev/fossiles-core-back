package com.fossiles.fossilescorebackend.application.service;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class LeatherMovingAverageTest {

    private static BigDecimal d(String value) {
        return new BigDecimal(value);
    }

    @Test
    void weightsSeveralReceiptsAndReplacesTheAverageAtZeroOrNegativeStock() {
        BigDecimal first = LeatherMovingAverage.next(BigDecimal.ZERO, null, d("10"), d("10"));
        BigDecimal higher = LeatherMovingAverage.next(d("10"), first, d("10"), d("30"));
        BigDecimal lower = LeatherMovingAverage.next(d("20"), higher, d("10"), d("2"));
        assertThat(first).isEqualByComparingTo("10.000000");
        assertThat(higher).isEqualByComparingTo("20.000000");
        assertThat(lower).isEqualByComparingTo("14.000000");

        assertThat(LeatherMovingAverage.next(BigDecimal.ZERO, d("9"), d("3"), d("12")))
                .isEqualByComparingTo("12.000000");
        assertThat(LeatherMovingAverage.next(d("-3"), d("10"), d("5"), d("25")))
                .isEqualByComparingTo("25.000000");
        assertThat(LeatherMovingAverage.next(d("6"), null, d("4"), d("15")))
                .isEqualByComparingTo("15.000000");
    }

    @Test
    void roundsHalfUpToSixDecimals() {
        // (1 * 1 + 2 * 2) / 3 = 1.6666...6
        assertThat(LeatherMovingAverage.next(d("1"), d("1"), d("2"), d("2")))
                .isEqualByComparingTo("1.666667");
    }
}
