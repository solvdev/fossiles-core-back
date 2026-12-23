package com.fossiles.fossilescorebackend.application.dto.response;

import java.math.BigDecimal;
import java.util.List;

/** Edición de recetas en lote (BOM y receta de cuero por color). */
public final class RecipeBulkDtos {

    private RecipeBulkDtos() {
    }

    /** Una línea de receta (bom_item) con su producto y material. */
    public record RecipeLine(Long bomItemId, Long bomId, String bomName, String bomColor, Long productId,
                             String productCode, String productName, String category, Long materialId,
                             String materialSku, String materialName, BigDecimal quantity, BigDecimal measurement,
                             String measurementUnit, BigDecimal unitCost) {
    }

    /** Producto con su receta activa resumida (para elegir origen y destinos). */
    public record ProductRecipeSummary(Long productId, String code, String name, String category, String status,
                                       int boms, int items) {
    }

    public record ReplaceMaterialRequest(List<Long> bomItemIds, Long toMaterialId, BigDecimal quantity) {
    }

    public record UpdateLinesRequest(List<Long> bomItemIds, BigDecimal quantity, BigDecimal measurement,
                                     String measurementUnit) {
    }

    public record RemoveLinesRequest(List<Long> bomItemIds) {
    }

    public record AddMaterialRequest(List<Long> productIds, Long materialId, BigDecimal quantity,
                                     BigDecimal measurement, String measurementUnit) {
    }

    /** Copia las líneas de la receta sourceBomId a los productos destino; replace = borra antes las suyas. */
    public record CopyRecipeRequest(Long sourceBomId, List<Long> targetProductIds, boolean replace) {
    }

    public record RecipeBulkResult(int changed, int skipped, List<String> warnings) {
    }

    // ------------------------------------------------------------------ cuero

    public record LeatherColor(Long colorId, String colorName, Long leatherMaterialId, String leatherName,
                               BigDecimal qtyPerUnit) {
    }

    public record LeatherRecipeRow(Long productId, String code, String name, String category, String status,
                                   BigDecimal leatherConsumption, List<LeatherColor> colors) {
    }

    /**
     * allColors = todos los colores del producto y su consumo general; si no, solo la fila de colorId
     * (colorId null = la fila sin color).
     */
    public record LeatherUpdate(Long productId, Long colorId, boolean allColors, BigDecimal qtyPerUnit) {
    }

    public record LeatherBulkRequest(List<LeatherUpdate> updates) {
    }
}
