package com.fossiles.fossilescorebackend.application.service.costing;

import com.fossiles.fossilescorebackend.application.service.LeatherMovingAverage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;

/**
 * Costo unitario de un producto, sin acceso a datos (se prueba solo).
 * <ul>
 *   <li>Materiales: la receta (BOM) activa con mayor subtotal de materiales (empate: mayor id), sin el cuero.
 *       Línea = cantidad × costo unitario × medida (si la medida es &gt; 0 y distinta de 1), igual que el reporte
 *       de costos que existía.</li>
 *   <li>Cuero: pies² de la receta ({@code product_variant_leather}) × el promedio móvil del material de esa receta.
 *       Si el material no tiene promedio, se usa el de la lista (cinchos aparte de bolsas).
 *       El costo «del producto» usa la fila sin color, o si no hay, la cantidad más repetida;
 *       un color con otra cantidad o con otro cuero sale aparte. Sin receta se usa el consumo de la ficha.</li>
 *   <li>Mano de obra: horas estándar ({@code prd_time}) × costo por hora (cinchos o mesas).</li>
 *   <li>Costo manual (reventa): si existe, es el costo total; los demás componentes quedan solo de referencia.</li>
 * </ul>
 */
public final class ProductCostMath {

    public static final int SCALE = 4;
    public static final String PACKAGING_PREFIX = "SUM";

    public static final String FLAG_NO_BOM = "SIN_RECETA";
    public static final String FLAG_NO_MATERIALS = "SIN_MATERIALES";
    public static final String FLAG_MATERIALS_WITHOUT_COST = "MATERIALES_SIN_COSTO";
    public static final String FLAG_NO_LEATHER = "SIN_CUERO";
    public static final String FLAG_NO_TIME = "SIN_TIEMPO";
    public static final String FLAG_MANUAL = "COSTO_MANUAL";
    public static final String FLAG_PACKAGING = "EMPAQUE";
    public static final String SOURCE_MOVING_AVG = "MOVING_AVG";
    public static final String SOURCE_LIST_FALLBACK = "LIST_AVG_FALLBACK";

    private ProductCostMath() {
    }

    public record ProductInput(long id, String code, boolean cincho, Double prdTime, BigDecimal leatherConsumption) {
        public boolean packaging() {
            return isPackaging(code);
        }
    }

    public record BomLine(long bomId, long materialId, BigDecimal quantity, BigDecimal measurement) {
    }

    public record MaterialInput(long id, BigDecimal unitCost, BigDecimal legacyCost, boolean leather) {
        /** unit_cost si es &gt; 0; si no, el costo legacy; null si ninguno sirve. */
        BigDecimal effectiveCost() {
            if (unitCost != null && unitCost.signum() > 0) {
                return unitCost;
            }
            if (legacyCost != null && legacyCost.signum() > 0) {
                return legacyCost;
            }
            return null;
        }
    }

    /**
     * Receta de cuero de un color; colorId null = todos los colores.
     * {@code movingAvg} null = el material no tiene promedio móvil y se usa la lista.
     */
    public record LeatherRecipe(Long colorId, Long materialId, String sku, BigDecimal qtyPerUnit, BigDecimal movingAvg) {
        public LeatherRecipe(Long colorId, BigDecimal qtyPerUnit) {
            this(colorId, null, null, qtyPerUnit, null);
        }
    }

    public record ResolvedLeather(Long materialId, String sku, BigDecimal unitCost, String source) {
    }

    public record Rates(BigDecimal leatherPrice, BigDecimal cinchoLeatherPrice, BigDecimal hourlyMesas,
                        BigDecimal hourlyCinchos) {
        public BigDecimal leatherPriceFor(boolean cincho) {
            return cincho ? cinchoLeatherPrice : leatherPrice;
        }
    }

    public record ColorCost(long colorId, BigDecimal leatherSqft, BigDecimal leatherCost, BigDecimal totalCost,
                            Long leatherMaterialId, String leatherSku, BigDecimal leatherAvgCost, String costSource) {
    }

    public record Result(
            BigDecimal materialCost,
            BigDecimal leatherSqft,
            BigDecimal leatherCost,
            BigDecimal laborHours,
            BigDecimal laborCost,
            BigDecimal manualCost,
            BigDecimal totalCost,
            Long bomId,
            int bomItems,
            int itemsWithoutCost,
            BigDecimal minLeatherSqft,
            BigDecimal maxLeatherSqft,
            List<ColorCost> colors,
            List<String> flags,
            Long leatherMaterialId,
            String leatherSku,
            BigDecimal leatherAvgCost,
            String costSource) {

        public boolean hasCost() {
            return totalCost != null && totalCost.signum() > 0;
        }
    }

    /** Materiales de cuero de cincho («CUERO DE CINCHO CASUAL / REVERSIBLE»): se reconocen por el nombre. */
    public static boolean isCinchoLeatherName(String materialName) {
        return materialName != null && materialName.toUpperCase(Locale.ROOT).contains("CINCHO");
    }

    public static boolean isPackaging(String code) {
        return code != null && code.trim().toUpperCase(Locale.ROOT).startsWith(PACKAGING_PREFIX);
    }

    /**
     * @param bomsById líneas de las recetas candidatas (activas; si no hay activas, todas) por id de BOM
     */
    public static Result compute(ProductInput product, Map<Long, List<BomLine>> bomsById,
                                 Map<Long, MaterialInput> materials, List<LeatherRecipe> leatherRecipes,
                                 BigDecimal manualCost, Rates rates) {
        List<String> flags = new ArrayList<>();
        if (product.packaging()) {
            flags.add(FLAG_PACKAGING);
        }

        // --- materiales: BOM con mayor subtotal
        Long bestBom = null;
        BigDecimal bestSub = null;
        int bestItems = 0;
        int bestWithoutCost = 0;
        if (bomsById != null) {
            for (Map.Entry<Long, List<BomLine>> e : bomsById.entrySet()) {
                List<BomLine> lines = e.getValue();
                if (lines == null || lines.isEmpty()) {
                    continue;
                }
                BigDecimal sub = BigDecimal.ZERO;
                int items = 0;
                int withoutCost = 0;
                for (BomLine line : lines) {
                    MaterialInput m = materials.get(line.materialId());
                    if (m != null && m.leather()) {
                        continue;
                    }
                    items++;
                    BigDecimal cost = m == null ? null : m.effectiveCost();
                    if (cost == null) {
                        withoutCost++;
                        continue;
                    }
                    sub = sub.add(lineCost(line, cost));
                }
                if (bestBom == null || sub.compareTo(bestSub) > 0
                        || (sub.compareTo(bestSub) == 0 && e.getKey() > bestBom)) {
                    bestBom = e.getKey();
                    bestSub = sub;
                    bestItems = items;
                    bestWithoutCost = withoutCost;
                }
            }
        }
        BigDecimal materialCost = bestSub == null ? BigDecimal.ZERO : bestSub;
        if (bestBom == null) {
            flags.add(FLAG_NO_BOM);
        } else if (materialCost.signum() == 0) {
            flags.add(FLAG_NO_MATERIALS);
        }
        if (bestWithoutCost > 0) {
            flags.add(FLAG_MATERIALS_WITHOUT_COST);
        }

        // --- cuero: promedio móvil del material de la receta; si no hay, el de la lista
        LeatherRecipe baseRecipe = defaultRecipe(leatherRecipes);
        ResolvedLeather baseLeather = resolveLeather(baseRecipe, product.cincho(), rates);
        BigDecimal defaultSqft = baseRecipe != null && baseRecipe.qtyPerUnit() != null
                ? baseRecipe.qtyPerUnit()
                : (product.leatherConsumption() == null ? BigDecimal.ZERO : product.leatherConsumption());
        BigDecimal minSqft = defaultSqft;
        BigDecimal maxSqft = defaultSqft;
        Map<Long, LeatherRecipe> colorRows = new TreeMap<>();
        if (leatherRecipes != null) {
            for (LeatherRecipe r : leatherRecipes) {
                if (r.colorId() == null || r.qtyPerUnit() == null) {
                    continue;
                }
                BigDecimal q = r.qtyPerUnit();
                minSqft = minSqft.min(q);
                maxSqft = maxSqft.max(q);
                boolean otherQty = q.compareTo(defaultSqft) != 0;
                boolean otherMaterial = r.materialId() != null
                        && (baseRecipe == null || !r.materialId().equals(baseRecipe.materialId()));
                if (otherQty || otherMaterial) {
                    colorRows.put(r.colorId(), r);
                }
            }
        }
        BigDecimal leatherCost = defaultSqft.multiply(baseLeather.unitCost());
        if (defaultSqft.signum() == 0 && !product.packaging()) {
            flags.add(FLAG_NO_LEATHER);
        }

        // --- mano de obra
        BigDecimal hours = product.prdTime() == null ? BigDecimal.ZERO : BigDecimal.valueOf(product.prdTime());
        BigDecimal hourly = nz(product.cincho() ? rates.hourlyCinchos() : rates.hourlyMesas());
        BigDecimal laborCost = hours.multiply(hourly);
        if (hours.signum() == 0 && !product.packaging()) {
            flags.add(FLAG_NO_TIME);
        }

        boolean manual = manualCost != null;
        if (manual) {
            flags.add(FLAG_MANUAL);
        }
        BigDecimal base = materialCost.add(laborCost);
        BigDecimal total = manual ? manualCost : base.add(leatherCost);

        List<ColorCost> colors = new ArrayList<>();
        if (!manual) {
            for (Map.Entry<Long, LeatherRecipe> c : colorRows.entrySet()) {
                LeatherRecipe recipe = c.getValue();
                ResolvedLeather row = resolveLeather(recipe, product.cincho(), rates);
                BigDecimal lc = recipe.qtyPerUnit().multiply(row.unitCost());
                colors.add(new ColorCost(c.getKey(), scale(recipe.qtyPerUnit()), scale(lc), scale(base.add(lc)),
                        row.materialId(), row.sku(), row.unitCost(), row.source()));
            }
        }

        return new Result(scale(materialCost), scale(defaultSqft), scale(leatherCost), hours.setScale(2, RoundingMode.HALF_UP),
                scale(laborCost), manual ? scale(manualCost) : null, scale(total), bestBom, bestItems, bestWithoutCost,
                scale(minSqft), scale(maxSqft), colors, flags, baseLeather.materialId(), baseLeather.sku(),
                baseLeather.unitCost(), baseLeather.source());
    }

    /** Fila sin color si existe; si no, una receta de la cantidad más repetida (empate: la mayor). */
    static LeatherRecipe defaultRecipe(List<LeatherRecipe> recipes) {
        if (recipes == null || recipes.isEmpty()) {
            return null;
        }
        for (LeatherRecipe r : recipes) {
            if (r.colorId() == null && r.qtyPerUnit() != null) {
                return r;
            }
        }
        Map<BigDecimal, Integer> counts = new HashMap<>();
        for (LeatherRecipe r : recipes) {
            if (r.qtyPerUnit() != null) {
                counts.merge(r.qtyPerUnit().stripTrailingZeros(), 1, Integer::sum);
            }
        }
        BigDecimal best = null;
        int bestCount = 0;
        for (Map.Entry<BigDecimal, Integer> e : counts.entrySet()) {
            if (e.getValue() > bestCount || (e.getValue() == bestCount && (best == null || e.getKey().compareTo(best) > 0))) {
                best = e.getKey();
                bestCount = e.getValue();
            }
        }
        if (best == null) {
            return null;
        }
        for (LeatherRecipe r : recipes) {
            if (r.qtyPerUnit() != null && r.qtyPerUnit().stripTrailingZeros().compareTo(best) == 0) {
                return r;
            }
        }
        return null;
    }

    /** Promedio móvil del material si existe; si no, el promedio de lista del tipo de producto. */
    public static ResolvedLeather resolveLeather(LeatherRecipe recipe, boolean cincho, Rates rates) {
        if (recipe != null && recipe.movingAvg() != null && recipe.movingAvg().signum() > 0) {
            return new ResolvedLeather(recipe.materialId(), recipe.sku(),
                    recipe.movingAvg().setScale(LeatherMovingAverage.SCALE, RoundingMode.HALF_UP), SOURCE_MOVING_AVG);
        }
        BigDecimal list = rates == null ? BigDecimal.ZERO : nz(rates.leatherPriceFor(cincho));
        return new ResolvedLeather(recipe == null ? null : recipe.materialId(), recipe == null ? null : recipe.sku(),
                scale(list), SOURCE_LIST_FALLBACK);
    }

    static BigDecimal lineCost(BomLine line, BigDecimal unitCost) {
        BigDecimal qty = nz(line.quantity());
        BigDecimal cost = qty.multiply(unitCost);
        BigDecimal measurement = line.measurement();
        if (measurement != null && measurement.signum() > 0 && measurement.compareTo(BigDecimal.ONE) != 0) {
            cost = cost.multiply(measurement);
        }
        return cost;
    }

    /** Promedio simple de los precios activos; null si no hay ninguno. */
    public static BigDecimal average(Collection<BigDecimal> prices) {
        BigDecimal sum = BigDecimal.ZERO;
        int n = 0;
        for (BigDecimal p : prices) {
            if (p != null) {
                sum = sum.add(p);
                n++;
            }
        }
        return n == 0 ? null : sum.divide(BigDecimal.valueOf(n), SCALE, RoundingMode.HALF_UP);
    }

    static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    static BigDecimal scale(BigDecimal v) {
        return v == null ? null : v.setScale(SCALE, RoundingMode.HALF_UP);
    }
}
