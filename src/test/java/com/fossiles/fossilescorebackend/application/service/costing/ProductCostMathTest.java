package com.fossiles.fossilescorebackend.application.service.costing;

import com.fossiles.fossilescorebackend.application.service.costing.ProductCostMath.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class ProductCostMathTest {

    private static final Rates RATES = new Rates(new BigDecimal("8.50"), new BigDecimal("17.40"),
            new BigDecimal("47.30"), new BigDecimal("55.00"));

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    private static Map<Long, MaterialInput> materials() {
        Map<Long, MaterialInput> m = new HashMap<>();
        m.put(1L, new MaterialInput(1, d("2.00"), null, false));      // hilo
        m.put(2L, new MaterialInput(2, null, d("5.00"), false));      // solo costo legacy
        m.put(3L, new MaterialInput(3, null, null, false));           // sin costo
        m.put(9L, new MaterialInput(9, d("7.75"), null, true));       // cuero: nunca suma en materiales
        return m;
    }

    @Test
    void sumsMaterialsLeatherAndLaborUsingTheMostExpensiveRecipe() {
        Map<Long, List<BomLine>> boms = new HashMap<>();
        boms.put(10L, List.of(new BomLine(10, 1, d("3"), null)));                       // 6.00
        boms.put(11L, List.of(new BomLine(11, 1, d("2"), d("1")), new BomLine(11, 2, d("1"), d("2")),
                new BomLine(11, 3, d("1"), null), new BomLine(11, 9, d("4"), null)));    // 4 + 10 = 14.00
        List<LeatherRecipe> leather = List.of(new LeatherRecipe(1L, d("1.75")), new LeatherRecipe(2L, d("1.75")),
                new LeatherRecipe(3L, d("2.00")));

        Result r = ProductCostMath.compute(new ProductInput(1, "B-14", false, 0.5, d("1.00")), boms, materials(),
                leather, null, RATES);

        assertThat(r.bomId()).isEqualTo(11L);
        assertThat(r.materialCost()).isEqualByComparingTo("14.00");
        assertThat(r.itemsWithoutCost()).isEqualTo(1);
        assertThat(r.bomItems()).isEqualTo(3); // el cuero no cuenta como ítem de materiales
        assertThat(r.leatherSqft()).isEqualByComparingTo("1.75"); // la más repetida, no la ficha
        assertThat(r.leatherCost()).isEqualByComparingTo("14.875");
        assertThat(r.laborCost()).isEqualByComparingTo("23.65");
        assertThat(r.totalCost()).isEqualByComparingTo("52.525");
        assertThat(r.flags()).containsExactly(ProductCostMath.FLAG_MATERIALS_WITHOUT_COST);
        // el color 3 usa 2 pies²: sale aparte con su total
        assertThat(r.colors()).hasSize(1);
        assertThat(r.colors().get(0).colorId()).isEqualTo(3L);
        assertThat(r.colors().get(0).totalCost()).isEqualByComparingTo("54.65"); // 14 + 23.65 + 17
        assertThat(r.minLeatherSqft()).isEqualByComparingTo("1.75");
        assertThat(r.maxLeatherSqft()).isEqualByComparingTo("2.00");
    }

    @Test
    void cinchoUsesCinchoHourlyCostAndRowWithoutColorWins() {
        List<LeatherRecipe> leather = List.of(new LeatherRecipe(null, d("1.50")), new LeatherRecipe(4L, d("1.50")));
        Result r = ProductCostMath.compute(new ProductInput(2, "FOSS-18", true, 0.2, null), Map.of(), materials(),
                leather, null, RATES);
        assertThat(r.leatherSqft()).isEqualByComparingTo("1.50");
        assertThat(r.laborCost()).isEqualByComparingTo("11.00");
        assertThat(r.leatherCost()).isEqualByComparingTo("26.10"); // cuero de cincho, no el de bolsas
        assertThat(r.colors()).isEmpty();
        assertThat(r.flags()).contains(ProductCostMath.FLAG_NO_BOM);
    }

    @Test
    void manualCostReplacesTheTotalAndFlagsMissingParts() {
        Result r = ProductCostMath.compute(new ProductInput(3, "T-100", true, null, null), null, materials(),
                null, d("42.00"), RATES);
        assertThat(r.totalCost()).isEqualByComparingTo("42.00");
        assertThat(r.manualCost()).isEqualByComparingTo("42.00");
        assertThat(r.flags()).contains(ProductCostMath.FLAG_MANUAL, ProductCostMath.FLAG_NO_LEATHER,
                ProductCostMath.FLAG_NO_TIME);
    }

    @Test
    void leatherFallsBackToTheProductSheetAndPackagingIsFlagged() {
        Result r = ProductCostMath.compute(new ProductInput(4, "AC-1", false, 1.0, d("2.00")), null, materials(),
                List.of(), null, RATES);
        assertThat(r.leatherCost()).isEqualByComparingTo("17.00");
        assertThat(ProductCostMath.compute(new ProductInput(5, "sum-bl-p", false, null, null), null, materials(),
                null, null, RATES).flags()).containsExactly(ProductCostMath.FLAG_PACKAGING, ProductCostMath.FLAG_NO_BOM);
    }

    @Test
    void movingAverageReplacesTheListPrice() {
        List<LeatherRecipe> leather = List.of(new LeatherRecipe(null, 9L, "CUE-9", d("2"), d("9.25")));
        Result r = ProductCostMath.compute(new ProductInput(8, "B-9", false, null, null), Map.of(), materials(),
                leather, null, RATES);
        assertThat(r.leatherCost()).isEqualByComparingTo("18.50");
        assertThat(r.costSource()).isEqualTo(ProductCostMath.SOURCE_MOVING_AVG);
        assertThat(r.leatherMaterialId()).isEqualTo(9L);
        assertThat(r.leatherSku()).isEqualTo("CUE-9");
        assertThat(r.leatherAvgCost()).isEqualByComparingTo("9.25");
    }

    @Test
    void missingMaterialAverageFallsBackToTheList() {
        List<LeatherRecipe> leather = List.of(new LeatherRecipe(null, 9L, "CUE-9", d("2"), null));
        Result bags = ProductCostMath.compute(new ProductInput(8, "B-9", false, null, null), Map.of(), materials(),
                leather, null, RATES);
        assertThat(bags.leatherCost()).isEqualByComparingTo("17.00");
        assertThat(bags.costSource()).isEqualTo(ProductCostMath.SOURCE_LIST_FALLBACK);
        assertThat(bags.leatherAvgCost()).isEqualByComparingTo("8.50");

        Result cincho = ProductCostMath.compute(new ProductInput(9, "FOSS-1", true, null, null), Map.of(), materials(),
                leather, null, RATES);
        assertThat(cincho.leatherCost()).isEqualByComparingTo("34.80");
        assertThat(cincho.leatherAvgCost()).isEqualByComparingTo("17.40");
        assertThat(cincho.costSource()).isEqualTo(ProductCostMath.SOURCE_LIST_FALLBACK);
    }

    @Test
    void averageIgnoresNullsAndEmptyIsNull() {
        assertThat(ProductCostMath.average(Arrays.asList(d("7.75"), null, d("9.25")))).isEqualByComparingTo("8.50");
        assertThat(ProductCostMath.average(List.of())).isNull();
    }

    @Test
    void costOfSalesSplitEstimatesOnlyWhatIsNotCovered() {
        TreeMap<LocalDate, KioskCostOfSalesService.DayCogs> days = new TreeMap<>();
        days.put(LocalDate.of(2026, 10, 1), new KioskCostOfSalesService.DayCogs(d("100"), d("700"), d("4"), d("0")));
        days.put(LocalDate.of(2026, 10, 5), new KioskCostOfSalesService.DayCogs(d("50"), d("300"), d("2"), d("1")));
        days.put(LocalDate.of(2026, 11, 1), new KioskCostOfSalesService.DayCogs(d("999"), d("999"), d("9"), d("0")));

        KioskCostOfSalesService.Split s = KioskCostOfSalesService.split(d("1500"), days, LocalDate.of(2026, 10, 1),
                LocalDate.of(2026, 10, 31), d("0.18"));

        assertThat(s.real()).isEqualByComparingTo("150");
        assertThat(s.estimatedBase()).isEqualByComparingTo("500");
        assertThat(s.estimated()).isEqualByComparingTo("90");
        assertThat(s.total()).isEqualByComparingTo("240");
        // lo cubierto nunca deja una base negativa (descuentos de la venta)
        assertThat(KioskCostOfSalesService.split(d("900"), days, LocalDate.of(2026, 10, 1),
                LocalDate.of(2026, 10, 31), d("0.18")).estimated()).isEqualByComparingTo("0");
    }
}
