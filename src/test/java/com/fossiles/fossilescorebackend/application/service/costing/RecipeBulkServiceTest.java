package com.fossiles.fossilescorebackend.application.service.costing;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecipeBulkServiceTest {

    @Test
    void requireIdsDropsNullsAndDuplicates() throws BusinessException {
        assertThat(RecipeBulkService.requireIds(Arrays.asList(3L, null, 3L, 5L))).containsExactly(3L, 5L);
    }

    @Test
    void requireIdsRejectsEmptyAndTooMany() {
        assertThatThrownBy(() -> RecipeBulkService.requireIds(List.of())).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> RecipeBulkService.requireIds(Arrays.asList(null, null)))
                .isInstanceOf(BusinessException.class);
        List<Long> many = new ArrayList<>();
        for (long i = 0; i <= RecipeBulkService.MAX_LINES; i++) {
            many.add(i);
        }
        assertThatThrownBy(() -> RecipeBulkService.requireIds(many)).isInstanceOf(BusinessException.class);
    }

    @Test
    void requireQtyMustBePositiveAndBounded() throws BusinessException {
        assertThat(RecipeBulkService.requireQty(new BigDecimal("1.5"), "x")).isEqualByComparingTo("1.5");
        assertThatThrownBy(() -> RecipeBulkService.requireQty(BigDecimal.ZERO, "La cantidad"))
                .hasMessageContaining("mayor que 0");
        assertThatThrownBy(() -> RecipeBulkService.requireQty(null, "La cantidad"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> RecipeBulkService.requireQty(new BigDecimal("10001"), "La cantidad"))
                .hasMessageContaining("demasiado grande");
    }
}
