package com.fossiles.fossilescorebackend.application.dto.store;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.List;

/** Pestaña «Pedidos» de la tienda en línea: los de la página nueva y los importados de la página anterior. */
public final class StoreOrderDtos {

    private StoreOrderDtos() {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OrderLine {
        @Size(max = 200)
        private String name;
        @Size(max = 100)
        private String color;
        @Size(max = 50)
        private String size;
        private Integer quantity;
        private BigDecimal unitPrice;
    }

    /** {@code date} en AAAA-MM-DDTHH:mm. Los de la página anterior no tienen venta: {@code saleNumber} trae la parecida. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OrderRow {
        private String orderNumber;
        private String date;
        private Long saleId;
        private String saleNumber;
        /** ENVL, cuando ya se preparó el envío. */
        private String shipmentNumber;
        private String status;
        private String customerName;
        private String phone;
        private String email;
        private String nit;
        private String address;
        private String paymentMethod;
        private String authorization;
        private String transactionId;
        private String cardLast4;
        private String promotionName;
        private String notes;
        private BigDecimal subtotal;
        private BigDecimal shipping;
        private BigDecimal discount;
        private BigDecimal total;
        private List<OrderLine> items;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OrderPage {
        private List<OrderRow> rows;
        private long total;
        private BigDecimal amount;
        private int page;
        private int pageSize;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LegacyImport {
        @NotEmpty(message = "El archivo no trae pedidos")
        @Size(max = 500, message = "Se importan hasta 500 pedidos por envío")
        @Valid
        private List<LegacyOrder> orders;
    }

    /** Pedido pagado de la página anterior. No existe campo para la tarjeta: nunca se importa. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LegacyOrder {
        @NotBlank(message = "Hay un pedido sin número")
        @Size(max = 30)
        private String orderNumber;
        /** AAAA-MM-DDTHH:mm:ss; vacío si la página anterior no la guardó bien. */
        private String date;
        @Size(max = 200)
        private String customerName;
        @Size(max = 50)
        private String phone;
        @Size(max = 200)
        private String email;
        @Size(max = 50)
        private String nit;
        @Size(max = 600)
        private String address;
        @Size(max = 2000)
        private String notes;
        @Size(max = 100)
        private String authorization;
        @Size(max = 100)
        private String transactionId;
        private BigDecimal subtotal;
        private BigDecimal shipping;
        private BigDecimal discount;
        @NotNull(message = "Hay un pedido sin total")
        private BigDecimal total;
        @Size(max = 200)
        @Valid
        private List<OrderLine> items;
    }

    @Data
    @AllArgsConstructor
    public static class ImportResult {
        private int imported;
        private int existing;
    }
}
