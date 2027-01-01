package com.fossiles.fossilescorebackend.application.dto.store;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.List;

/** Contrato de la API que consume la tienda en línea (servidor a servidor, /api/public/store). */
public final class StoreDtos {

    private StoreDtos() {
    }

    // ─── Catálogo ───────────────────────────────────────────────────

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CatalogResponse {
        /** Instante ISO-8601 (UTC) en que se armó el catálogo. */
        private String generatedAt;
        private List<CatalogProduct> products;
        /** Portada, fotos de categorías, tiendas y ajustes que se editan en el gestor. */
        private StoreSiteDtos.SiteContent site;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CatalogProduct {
        private Long id;
        private String code;
        private String name;
        private String department;
        private String section;
        private String group;
        private String description;
        /** Precio normal. */
        private BigDecimal price;
        /** Precio rebajado; null si no hay rebaja. */
        private BigDecimal salePrice;
        private Integer sortOrder;
        private Boolean featured;
        /** Enlace de inserción (YouTube o Vimeo). */
        private String videoUrl;
        private String measures;
        private List<String> sizes;
        /** Imágenes generales (sin color). */
        private List<CatalogImage> images;
        /** Solo colores con al menos una imagen. */
        private List<CatalogColor> colors;
        /** Reseñas aprobadas, de la más nueva a la más vieja. */
        private List<StoreCustomerDtos.CatalogReview> reviews;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CatalogImage {
        private String url;
        private String thumbUrl;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CatalogColor {
        private Long id;
        private String name;
        private List<CatalogImage> images;
    }

    // ─── Pedidos ────────────────────────────────────────────────────

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OrderRequest {
        /** Identificador del pedido en la tienda; el mismo id nunca crea dos ventas. */
        @NotBlank(message = "Falta el identificador del pedido")
        @Pattern(regexp = "[A-Za-z0-9-]{6,64}", message = "Identificador de pedido inválido")
        private String storeOrderId;

        @NotBlank(message = "Falta el nombre del cliente")
        @Size(max = 200)
        private String customerName;

        @Email(message = "Correo inválido")
        @Size(max = 200)
        private String email;

        @NotBlank(message = "Falta el teléfono")
        @Size(max = 50)
        private String phone;

        @NotBlank(message = "Falta la dirección")
        @Size(max = 400)
        private String address;

        /** Departamento de Guatemala (texto). */
        @NotBlank(message = "Falta el departamento")
        @Size(max = 80)
        private String department;

        @Size(max = 1000)
        private String notes;

        @Size(max = 50)
        private String nit;

        private Boolean giftWrap;

        @NotNull(message = "Falta el costo de envío")
        @DecimalMin(value = "0", message = "El costo de envío no puede ser negativo")
        @DecimalMax(value = "100000", message = "Costo de envío fuera de rango")
        private BigDecimal shippingCost;

        @Size(max = 200)
        private String paymentAuthorization;

        @Size(max = 100)
        private String transactionId;

        /** Últimos 4 dígitos de la tarjeta, solo para identificar el pago. */
        @Pattern(regexp = "\\d{4}", message = "Últimos 4 dígitos inválidos")
        private String cardLast4;

        /** TARJETA (pagado con BAC, por omisión) o CONTRA_ENTREGA (se cobra al entregar). */
        @Pattern(regexp = "TARJETA|CONTRA_ENTREGA", message = "Forma de pago inválida")
        private String paymentMethod;

        /** Promoción aplicada en el carrito (los precios de las líneas ya la traen). */
        @Size(max = 150)
        private String promotionName;

        @DecimalMin(value = "0")
        @DecimalMax(value = "100000")
        private BigDecimal promotionDiscount;

        /** Código de cliente (FOS-7K3P) que escribió el comprador; los precios de las líneas ya traen su descuento. */
        @Size(max = 20)
        private String customerCode;

        @DecimalMin(value = "0")
        @DecimalMax(value = "100000")
        private BigDecimal codeDiscount;

        @NotEmpty(message = "El pedido no tiene productos")
        @Size(max = 30, message = "El pedido admite hasta 30 líneas")
        @Valid
        private List<OrderItem> items;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OrderItem {
        @NotNull(message = "Falta el producto")
        private Long productId;

        private Long colorId;

        @Size(max = 50)
        private String size;

        @NotNull(message = "Falta la cantidad")
        @Min(value = 1, message = "La cantidad mínima es 1")
        @Max(value = 10, message = "La cantidad máxima es 10")
        private Integer quantity;

        /** Precio cobrado por unidad. Si no viene, se toma el precio vigente del producto. */
        @DecimalMin(value = "0", message = "El precio no puede ser negativo")
        @DecimalMax(value = "1000000", message = "Precio fuera de rango")
        private BigDecimal unitPrice;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OrderResponse {
        private Long saleId;
        private String saleNumber;
        /** true: pedido contra entrega recibido que todavía espera confirmación; aún no hay venta. */
        private Boolean pending;
    }

    /** NIT que el cliente escribió en la página (sin guiones). */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TaxpayerRequest {
        @NotBlank(message = "Falta el NIT")
        @Pattern(regexp = "[0-9]{1,12}[0-9Kk]", message = "NIT inválido")
        private String nit;
    }

    /** Nombre del NIT en SAT; null si no se encontró o la consulta no respondió. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TaxpayerResponse {
        private String name;
    }

    /** Carrito que la página manda a cotizar con promociones. */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class QuoteRequest {
        @NotEmpty(message = "El carrito está vacío")
        @Size(max = 30)
        @Valid
        private List<OrderItem> items;

        @Pattern(regexp = "TARJETA|CONTRA_ENTREGA", message = "Forma de pago inválida")
        private String paymentMethod;

        /** Código de cliente y el celular de la compra: solo vale con el mismo celular. */
        @Size(max = 20)
        private String customerCode;

        @Size(max = 50)
        private String phone;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class QuoteLine {
        private Integer index;
        /** Precio unitario final de la línea: con la promoción o con el descuento web, el que salga más barato. */
        private BigDecimal unitPrice;
        private String note;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class QuoteResponse {
        /** Promoción que se usó, o null si quedó el precio web. */
        private String promotionName;
        private BigDecimal promotionDiscount;
        /** null sin código; APPLIED, REGISTERED (sin descuento hoy), PROMO_BETTER o INVALID. */
        private String codeStatus;
        private String customerCode;
        private BigDecimal codeDiscount;
        private List<QuoteLine> lines;
    }
}
