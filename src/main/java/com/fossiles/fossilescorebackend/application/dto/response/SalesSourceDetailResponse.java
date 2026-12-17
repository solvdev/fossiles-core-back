package com.fossiles.fossilescorebackend.application.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SalesSourceDetailResponse {
    private String channel;
    private String label;
    private LocalDate startDate;
    private LocalDate endDate;
    private LocalDate previousStartDate;
    private LocalDate previousEndDate;
    private SourceKpis kpis;
    private List<DailyPoint> dailySeries;
    private List<TrendPoint> monthlyTrend;
    private List<ProductRank> topProducts;
    private List<SaleRow> recentSales;
    private Map<String, List<BreakdownRow>> breakdowns;
    private List<KioskOption> kioskOptions;
    /** Solo Vendedor LF: top de productos por cartera (claves OPV y OPC). */
    private Map<String, List<ProductRank>> topProductsByKind;
    /** Solo Vendedor LF: lo que deben hoy, lo cobrado y lo devuelto en el periodo. */
    private VendorReceivables receivables;
    /** Solo Vendedor LF: clientes con compra en el periodo o con saldo pendiente. */
    private List<VendorCustomerRow> customers;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SourceKpis {
        private BigDecimal totalAmount;
        private BigDecimal productAmount;
        private BigDecimal packagingAmount;
        private BigDecimal shippingAmount;
        /**
         * Parte del total que viene del histórico de Finanzas kioscos (sin tickets ni desglose):
         * {@code max(0, total - producto - empaque)} en el canal KIOSKO; 0.00 en los demás canales.
         */
        private BigDecimal historicalAmount;
        private BigDecimal previousTotalAmount;
        private BigDecimal growthPercent;
        private BigDecimal dailyAmount;
        private int salesCount;
        private BigDecimal unitsFinished;
        private BigDecimal avgTicket;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DailyPoint {
        private LocalDate date;
        private BigDecimal amount;
        private int count;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TrendPoint {
        private String label;
        private int year;
        private int month;
        private BigDecimal amount;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ProductRank {
        private Long productId;
        private String productCode;
        private String productName;
        private BigDecimal units;
        private BigDecimal amount;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BreakdownRow {
        private String key;
        private String label;
        private int count;
        private BigDecimal amount;
        private BigDecimal sharePercent;
        /**
         * Categoría de ventas del kiosko ("A", "B", "C" o null = sin clasificar). Solo la llena
         * {@code breakdowns.byKiosk}; en los demás desgloses y canales siempre es null.
         */
        private String category;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SaleRow {
        private Long id;
        private LocalDate saleDate;
        private String reference;
        private String productLabel;
        private BigDecimal quantity;
        private BigDecimal totalAmount;
        private String status;
        private String party;
        /** Solo Vendedor LF: cartera del documento (OPV / OPC). */
        private String kind;
        /** Solo Vendedor LF: lo que falta cobrar del documento. */
        private BigDecimal pendingAmount;
    }

    /** Cuentas por cobrar de Luis Felipe. Los saldos son a hoy; cobrado y devoluciones, del periodo. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class VendorReceivables {
        private BigDecimal balanceDue;
        private BigDecimal balanceDueOpv;
        private BigDecimal balanceDueOpc;
        /** Saldo a favor de clientes (pagaron de más). */
        private BigDecimal creditBalance;
        private int customersWithBalance;
        private int pendingDocuments;
        private BigDecimal collectedAmount;
        private BigDecimal collectedOpv;
        private BigDecimal collectedOpc;
        private int paymentsCount;
        private BigDecimal returnsAmount;
        private BigDecimal creditNotesAmount;
        /** Antigüedad de lo pendiente por fecha del documento: 0-30, 31-60, 61-90, más de 90 días. */
        private List<AgingBucket> aging;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AgingBucket {
        private String key;
        private String label;
        private BigDecimal amount;
        private int count;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class VendorCustomerRow {
        private Long customerId;
        private String customerName;
        private String routeLabel;
        /** Despachado en el periodo (cargos + costo de envío). */
        private BigDecimal purchasedAmount;
        private BigDecimal purchasedOpv;
        private BigDecimal purchasedOpc;
        private int documents;
        private BigDecimal units;
        private BigDecimal collectedAmount;
        /** Saldo a hoy (neto de toda su cuenta, como en Cuentas por cobrar). */
        private BigDecimal balanceDue;
        private BigDecimal balanceDueOpv;
        private BigDecimal balanceDueOpc;
        /** Fecha del documento pendiente más antiguo. */
        private LocalDate oldestPendingDate;
        private LocalDate lastPurchaseDate;
        private LocalDate lastPaymentDate;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class KioskOption {
        /** Id del sitio de Finanzas kioscos: valor del selector y del parámetro {@code siteId}. */
        private Long siteId;
        /** Id de la location POS ligada al sitio; null si es un sitio histórico (sin kiosko POS). */
        private Long kioskId;
        /** Código de la location POS, o "" si el sitio es histórico. */
        private String kioskCode;
        /** Nombre del sitio. */
        private String kioskName;
        /** Categoría de ventas del sitio ("A", "B", "C" o null = sin clasificar). */
        private String category;
    }
}
