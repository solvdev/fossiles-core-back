package com.fossiles.fossilescorebackend.application.dto.store;

import com.fossiles.fossilescorebackend.application.dto.store.StoreOrderDtos.OrderLine;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.List;

/** Lo que el cliente hace en la tienda después de comprar (o sin terminar de comprar): seguimiento, reseñas y carritos sin pagar. */
public final class StoreCustomerDtos {

    private StoreCustomerDtos() {
    }

    // ─── Seguimiento ────────────────────────────────────────────────

    @Data
    public static class TrackingRequest {
        @NotBlank
        @Size(max = 40)
        private String orderNumber;
        /** El teléfono del pedido: sin él no se muestra nada. */
        @NotBlank
        @Size(max = 30)
        private String phone;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TrackingResponse {
        private boolean found;
        private String orderNumber;
        private String status;
        /** AAAA-MM-DD */
        private String date;
        private String carrier;
        private String guideNumber;
        private String dispatchedAt;
        /** Motivo, cuando el pedido fue descartado o anulado. */
        private String reason;
        private List<OrderLine> items;
    }

    // ─── Reseñas ────────────────────────────────────────────────────

    @Data
    public static class ReviewRequest {
        @NotBlank
        @Size(max = 40)
        private String storeOrderId;
        @NotNull
        private Long productId;
        @NotBlank
        @Size(max = 60)
        private String customerName;
        @NotNull
        @Min(1)
        @Max(5)
        private Integer rating;
        @Size(max = 1000)
        private String comment;
    }

    @Data
    @AllArgsConstructor
    public static class ReviewResult {
        /** SAVED, EXISTS (ya había calificado ese producto) o NOT_BOUGHT. */
        private String result;
    }

    /** Reseña aprobada, como sale en la página. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CatalogReview {
        private String name;
        private Integer rating;
        private String comment;
        private String date;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ReviewRow {
        private Long id;
        private Long productId;
        private String productName;
        private String orderNumber;
        private String customerName;
        private Integer rating;
        private String comment;
        /** PENDING, APPROVED o REJECTED. */
        private String status;
        private String date;
    }

    @Data
    public static class ReviewStatus {
        @NotBlank
        @Pattern(regexp = "PENDING|APPROVED|REJECTED")
        private String status;
    }

    // ─── Carritos sin pagar ─────────────────────────────────────────

    @Data
    public static class AbandonedRequest {
        @NotBlank
        @Size(max = 40)
        private String storeOrderId;
        @NotBlank
        @Size(max = 200)
        private String customerName;
        @NotBlank
        @Size(max = 50)
        private String phone;
        @Size(max = 200)
        private String email;
        @NotNull
        @DecimalMin("0")
        private BigDecimal total;
        /** Enlace para terminar de pagar ese mismo pedido. */
        @Size(max = 300)
        @Pattern(regexp = "https://[^\\s\"'<>]+")
        private String payUrl;
        /** Cuándo se hizo el pedido, AAAA-MM-DDTHH:mm:ss. */
        @Size(max = 25)
        private String createdAt;
        @Valid
        @Size(max = 60)
        private List<OrderLine> items;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AbandonedRow {
        private Long id;
        private String orderNumber;
        private String date;
        private String customerName;
        private String phone;
        private String email;
        private BigDecimal total;
        private String payUrl;
        private String contactedAt;
        private List<OrderLine> items;
    }

    @Data
    public static class Contacted {
        @NotNull
        private Boolean contacted;
    }
}
