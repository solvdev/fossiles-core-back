package com.fossiles.fossilescorebackend.application.dto.response;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/** Peticiones y respuestas del módulo Costeo de productos ({@code /api/product-costing}). */
public final class ProductCostingDtos {

    private ProductCostingDtos() {
    }

    // ------------------------------------------------------------------ Ajustes

    public record LeatherPrice(Long id, Long supplierId, String supplierName, BigDecimal pricePerSqft,
                               boolean active, LocalDateTime updatedAt, boolean cincho) {
    }

    /** Planilla y minutos de la configuración de manufactura (mismas claves que Ajustes del sistema). */
    public record Labor(BigDecimal payrollMesas, BigDecimal payrollCinchos, BigDecimal payrollWarehouse,
                        Integer minutesMesas, Integer minutesCinchos, Integer tablesMesas,
                        BigDecimal hourlyMesas, BigDecimal hourlyCinchos, String cinchosSource) {
    }

    public record VersionSummary(Long id, LocalDate effectiveFrom, String note, BigDecimal leatherPrice,
                                 BigDecimal cinchoLeatherPrice, BigDecimal hourlyMesas, BigDecimal hourlyCinchos, int productsCount,
                                 LocalDateTime createdAt, String createdBy) {
    }

    public record Settings(List<LeatherPrice> leatherPrices, BigDecimal leatherAverage, boolean leatherDefault,
                           BigDecimal cinchoLeatherAverage, boolean cinchoLeatherDefault, Labor labor, VersionSummary currentVersion, int versionsCount) {
    }

    public record LeatherPriceInput(Long supplierId, String supplierName, BigDecimal pricePerSqft, Boolean active,
                                    Boolean cincho) {
    }

    public record LeatherPricesRequest(List<LeatherPriceInput> prices, Boolean applyToMaterials) {
    }

    public record LaborRequest(BigDecimal payrollMesas, BigDecimal payrollCinchos, BigDecimal payrollWarehouse,
                               Integer minutesMesas, Integer minutesCinchos, Integer tablesMesas) {
    }

    // ------------------------------------------------------------------ Productos

    public record ColorCost(Long colorId, String colorName, BigDecimal leatherSqft, BigDecimal totalCost,
                            Long leatherMaterialId, String leatherSku, BigDecimal leatherAvgCost, String costSource) {
    }

    public record ProductRow(Long productId, String code, String name, String categoryCode, String categoryName,
                             String status, BigDecimal salePrice, BigDecimal prdTime,
                             BigDecimal materialCost, BigDecimal leatherSqft, BigDecimal leatherCost,
                             BigDecimal laborCost, BigDecimal manualCost, String manualNote, BigDecimal totalCost,
                             BigDecimal costPct, BigDecimal savedCost, BigDecimal minLeatherSqft,
                             BigDecimal maxLeatherSqft, int bomItems, int itemsWithoutCost, Long bomId,
                             List<ColorCost> colors, List<String> flags,
                             Long leatherMaterialId, String leatherSku, BigDecimal leatherAvgCost, String costSource) {
    }

    public record ProductsResponse(Settings settings, List<ProductRow> products) {
    }

    /** Cambio de un producto: solo se tocan los campos presentes (clearManualCost quita el costo manual). */
    public record ProductUpdate(Long productId, BigDecimal prdTime, BigDecimal manualCost, Boolean clearManualCost,
                                String manualNote) {
    }

    public record ProductsBulkRequest(List<ProductUpdate> updates) {
    }

    public record BulkResult(int updated, List<String> warnings) {
    }

    // ------------------------------------------------------------------ Materiales

    public record MaterialRow(Long materialId, String sku, String name, String supplierName, String uom,
                              BigDecimal unitCost, BigDecimal purchasePrice, BigDecimal purchaseQuantity,
                              boolean leather, String status, int usedInProducts, LocalDateTime updatedAt) {
    }

    public record MaterialCostUpdate(Long materialId, BigDecimal unitCost) {
    }

    /** Lista de costos nuevos, o materialIds + percent (p. ej. 5 = +5 %, -3 = -3 %). */
    public record MaterialsBulkRequest(List<MaterialCostUpdate> updates, List<Long> materialIds, BigDecimal percent) {
    }

    // ------------------------------------------------------------------ Versiones

    public record VersionRequest(LocalDate effectiveFrom, String note) {
    }

    // ------------------------------------------------------------------ Costo de lo vendido

    /** Costo de lo vendido de un kiosco (o total). productCost = real + estimado. */
    public record CostOfSales(Long siteId, String name, BigDecimal sales, BigDecimal productCost,
                              BigDecimal realCost, BigDecimal estimatedCost, BigDecimal costPct,
                              BigDecimal coveragePct, BigDecimal units, BigDecimal unitsWithoutCost) {
    }

    public record CostOfSalesResponse(LocalDate from, LocalDate to, CostOfSales totals, List<CostOfSales> sites,
                                      boolean hasVersions, String note) {
    }

    /**
     * Un producto en el desglose del costo de lo vendido (solo ventas del POS, sin empaques).
     *
     * @param realCost         Σ cantidad × costo vigente en la fecha (solo unidades con costo)
     * @param unitCost         costo promedio por unidad con costo
     * @param costPct          costo real / lo vendido de esas mismas unidades
     * @param sharePct         parte del costo real total del periodo
     * @param unitsWithoutCost unidades sin costo en Costeo (esas se estiman con el %)
     */
    public record CostOfSalesProduct(Long productId, String code, String name, BigDecimal units, BigDecimal sales,
                                     BigDecimal realCost, BigDecimal unitCost, BigDecimal costPct,
                                     BigDecimal sharePct, BigDecimal unitsWithoutCost, BigDecimal salesWithoutCost) {
    }

    /** Desglose por producto: con costo (mayor costo primero) y sin costo (mayor venta primero). */
    public record CostOfSalesProductsResponse(LocalDate from, LocalDate to, BigDecimal realCost, BigDecimal units,
                                              BigDecimal sales, List<CostOfSalesProduct> products,
                                              List<CostOfSalesProduct> withoutCost, boolean hasVersions,
                                              String note) {
    }
}
