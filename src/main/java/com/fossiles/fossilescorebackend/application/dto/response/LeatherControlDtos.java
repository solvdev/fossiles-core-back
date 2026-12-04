package com.fossiles.fossilescorebackend.application.dto.response;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Respuestas de Control de Cuero ({@code /api/leather/control}): existencias valorizadas, movimientos
 * paginados, kardex con saldo y órdenes que esperan cuero. La existencia se valoriza al promedio móvil
 * del cuero ({@code stockValue} = pies² × avgCost, escala 2). Si el cuero no tiene promedio, se usa el
 * de la lista: cinchos con el suyo y el resto con el general.
 */
public final class LeatherControlDtos {

    private LeatherControlDtos() {
    }

    /** Precio con que se valoriza: promedio de los proveedores activos o el de respaldo. */
    public record Price(BigDecimal pricePerSqft, boolean isDefault, long suppliers,
                        BigDecimal cinchoPricePerSqft, boolean cinchoIsDefault, long cinchoSuppliers) {
        /** Precio que le toca a un cuero según sea de cincho o no. */
        public BigDecimal forCincho(boolean cincho) {
            return cincho ? cinchoPricePerSqft : pricePerSqft;
        }
    }

    public record OverviewTotals(BigDecimal stockFt2, BigDecimal stockValue,
                                 BigDecimal receivedFt2, BigDecimal receivedValue, BigDecimal receivedPurchaseCost,
                                 BigDecimal deliveredFt2, BigDecimal deliveredValue,
                                 BigDecimal pendingFt2, BigDecimal pendingValue, int pendingTasks, int pendingNoRecipe,
                                 int leathers, int withStock, int outOfStock, int shortages,
                                 int receptions, int deliveries) {
    }

    /** Un cuero: existencia, lo que entró y salió en el periodo, lo que piden las tareas y su cobertura. */
    public record OverviewRow(Long materialId, String name, String sku, Long colorId, String colorName,
                              boolean primary,
                              BigDecimal stockFt2, BigDecimal stockValue,
                              BigDecimal receivedFt2, BigDecimal deliveredFt2, BigDecimal deliveredValue,
                              BigDecimal pendingFt2, BigDecimal shortageFt2,
                              BigDecimal avgDailyUse, Integer coverageDays,
                              BigDecimal lastUnitCost, LocalDate lastMovementDate, int movements,
                              boolean cincho, BigDecimal pricePerSqft,
                              BigDecimal avgCost, LocalDateTime avgCostUpdatedAt, LocalDate lastReceiptDate) {
    }

    public record DailyPoint(LocalDate date, BigDecimal receivedFt2, BigDecimal deliveredFt2) {
    }

    public record Overview(LocalDate from, LocalDate to, Price price, OverviewTotals totals,
                           List<OverviewRow> rows, List<DailyPoint> daily) {
    }

    /** Movimiento con todo lo que se muestra (sin consultas por fila). */
    public record Movement(Long id, String movementType, Long materialId, String materialName, String materialSku,
                           String colorName, BigDecimal quantity, BigDecimal unitCost, BigDecimal totalCost,
                           BigDecimal value, LocalDate movementDate,
                           Long supplierId, String supplierName, String purchaseDocument,
                           Long productionOrderId, String productionOrderCode, String orderType,
                           Long requisitionId, String requisitionCode, String taskCode,
                           String productCode, String productName,
                           String deliveredBy, String receivedBy, String observations,
                           BigDecimal balanceAfter, LocalDateTime createdAt) {
    }

    public record MovementSummary(int count, BigDecimal receivedFt2, BigDecimal receivedValue,
                                  BigDecimal deliveredFt2, BigDecimal deliveredValue, int cancelled) {
    }

    public record MovementPage(List<Movement> items, int page, int size, long total, MovementSummary summary,
                               Price price) {
    }

    public record KardexRow(Long id, LocalDate movementDate, String movementType, String reference, String detail,
                            BigDecimal inFt2, BigDecimal outFt2, BigDecimal balanceFt2,
                            BigDecimal inValue, BigDecimal outValue, BigDecimal balanceValue,
                            BigDecimal unitCost, String deliveredBy, String receivedBy, boolean cancelled) {
    }

    public record Kardex(Long materialId, String materialName, String materialSku, String colorName,
                         LocalDate from, LocalDate to, Price price,
                         BigDecimal openingFt2, BigDecimal openingValue,
                         BigDecimal inFt2, BigDecimal outFt2, BigDecimal closingFt2, BigDecimal closingValue,
                         BigDecimal currentStockFt2, List<KardexRow> rows) {
    }

    /** Línea de una OP que espera cuero (para la entrega desde Control de Cuero). */
    public record DeliveryOrderItem(Long id, Long productId, String productCode, String productName,
                                    String colorName, Integer quantity, BigDecimal leatherConsumption,
                                    BigDecimal leatherTotal, String observations) {
    }

    public record DeliveryOrder(Long id, String code, String orderType, String status, String customerName,
                                String sellerName, LocalDate startDate, LocalDateTime createdAt,
                                LocalDate deliveryDate, int pendingLeatherTasks, int tasks,
                                List<DeliveryOrderItem> items) {
    }
}
