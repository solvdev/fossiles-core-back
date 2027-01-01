package com.fossiles.fossilescorebackend.application.dto.store;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/** Contenido de la tienda en línea que no es de un producto: portada, fotos de categorías, tiendas y ajustes. */
public final class StoreSiteDtos {

    private StoreSiteDtos() {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Slide {
        private Long id;
        @Size(max = 120, message = "El título admite hasta 120 caracteres")
        private String title;
        @Size(max = 250, message = "El texto admite hasta 250 caracteres")
        private String subtitle;
        @Size(max = 40, message = "El botón admite hasta 40 caracteres")
        private String buttonText;
        @Size(max = 300, message = "El enlace admite hasta 300 caracteres")
        private String linkUrl;
        @NotBlank(message = "Falta la foto")
        @Size(max = 500)
        private String imageUrl;
        @Size(max = 500)
        private String mobileImageUrl;
        @Min(value = 0, message = "El orden no puede ser negativo")
        @Max(value = 100000, message = "El orden es demasiado grande")
        private Integer sortOrder;
        private Boolean active;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SectionImage {
        @NotBlank(message = "Falta la categoría")
        @Size(max = 20)
        private String department;
        /** Vacío = la foto de la categoría completa. */
        @Size(max = 40)
        private String section;
        @NotBlank(message = "Falta la foto")
        @Size(max = 500)
        private String imageUrl;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Location {
        private Long id;
        @NotBlank(message = "Falta el nombre")
        @Size(max = 120, message = "El nombre admite hasta 120 caracteres")
        private String name;
        @Size(max = 300, message = "La dirección admite hasta 300 caracteres")
        private String address;
        @Size(max = 60, message = "El departamento admite hasta 60 caracteres")
        private String department;
        @Size(max = 40, message = "El teléfono admite hasta 40 caracteres")
        private String phone;
        @Size(max = 600, message = "El enlace del mapa admite hasta 600 caracteres")
        private String mapUrl;
        @Size(max = 500)
        private String photoUrl;
        @Size(max = 500)
        private String logoUrl;
        /** Una línea por día, p. ej. «Lunes: 10:00 - 20:00». */
        @Size(max = 1000, message = "El horario admite hasta 1000 caracteres")
        private String hours;
        @Min(value = 0, message = "El orden no puede ser negativo")
        @Max(value = 100000, message = "El orden es demasiado grande")
        private Integer sortOrder;
        private Boolean active;
    }

    /** Lo que la página pide junto con el catálogo. Solo lo activo. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SiteContent {
        private List<Slide> slides;
        private List<SectionImage> sectionImages;
        private List<Location> locations;
        private Map<String, String> settings;
        /** Promociones en línea que aplican ahora, para la barra de arriba. */
        private List<PromotionNotice> promotions;
    }

    /** {@code endDate} en formato AAAA-MM-DD; {@code paymentMethods} vacío = cualquiera (TARJETA, EFECTIVO). */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PromotionNotice {
        private String name;
        private String endDate;
        private List<String> paymentMethods;
    }
}
