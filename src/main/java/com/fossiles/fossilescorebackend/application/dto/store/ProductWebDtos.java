package com.fossiles.fossilescorebackend.application.dto.store;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.List;

/** Gestor de la tienda en línea: qué productos y colores se publican en la web. */
public final class ProductWebDtos {

    private ProductWebDtos() {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ProductWebRow {
        private Long productId;
        private String code;
        private String name;
        private String category;
        private BigDecimal price;
        /** Precio rebajado; null si no hay rebaja. */
        private BigDecimal salePrice;
        private String cover;
        private Boolean published;
        private Boolean featured;
        private String webName;
        private String department;
        private String section;
        private String webGroup;
        private String description;
        private Integer sortOrder;
        /** Enlace de inserción del video (YouTube o Vimeo). */
        private String videoUrl;
        private String measures;
        /** Descuento solo para la web, en %. */
        private BigDecimal discountPercent;
        private Integer generalPhotos;
        /** true = la foto es la de referencia del producto: todavía no tiene fotos propias. */
        private Boolean referencePhoto;
        private List<ColorRow> colors;
        /** Lo que impide publicarlo, en palabras («una foto», «la sección»). Vacío = se puede publicar. */
        private List<String> missing;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ColorRow {
        private String name;
        private String cover;
        private Integer photos;
        private Boolean hidden;
        /** false = el color no está en el catálogo de colores y la web no lo puede vender. */
        private Boolean known;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ProductWebRequest {
        private Boolean published;
        private Boolean featured;

        @Size(max = 150, message = "El nombre web admite hasta 150 caracteres")
        private String webName;

        @Size(max = 20, message = "Categoría inválida")
        private String department;

        @Size(max = 40, message = "La sección admite hasta 40 caracteres")
        private String section;

        @Size(max = 80, message = "El grupo admite hasta 80 caracteres")
        private String webGroup;

        @Size(max = 5000, message = "La descripción admite hasta 5000 caracteres")
        private String description;

        @Min(value = 0, message = "El orden no puede ser negativo")
        @Max(value = 100000, message = "El orden es demasiado grande")
        private Integer sortOrder;

        /** Colores que no se muestran en la web. */
        @Size(max = 100, message = "Demasiados colores")
        private List<@Size(max = 80) String> hiddenColors;

        /** Enlace de YouTube o Vimeo, o el iframe completo. Vacío = sin video. */
        @Size(max = 2000, message = "El video es demasiado largo")
        private String videoUrl;

        @Size(max = 2000, message = "Las medidas admiten hasta 2000 caracteres")
        private String measures;

        @DecimalMin(value = "0", message = "El descuento no puede ser negativo")
        @DecimalMax(value = "90", message = "El descuento web admite hasta 90 %")
        private BigDecimal discountPercent;
    }

    /** Descuento web a varios productos a la vez (como «Descuentos» de la página vieja). */
    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DiscountRequest {
        /** ALL = todos los publicados; DEPARTMENT = una categoría; SECTION = una sección; PRODUCTS = los elegidos. */
        @jakarta.validation.constraints.NotBlank(message = "Elige a qué productos aplicar el descuento")
        private String scope;
        private String department;
        private String section;
        @Size(max = 1000, message = "Demasiados productos a la vez")
        private List<Long> productIds;
        /** 0 o vacío = quitar el descuento web. */
        @DecimalMin(value = "0", message = "El descuento no puede ser negativo")
        @DecimalMax(value = "90", message = "El descuento web admite hasta 90 %")
        private BigDecimal percent;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PublishRequest {
        @NotEmpty(message = "Elige al menos un producto")
        @Size(max = 1000, message = "Demasiados productos a la vez")
        private List<Long> productIds;
        private boolean published;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PublishResponse {
        private int changed;
        /** Los que no se publicaron, con lo que les falta. */
        private List<String> skipped;
    }
}
