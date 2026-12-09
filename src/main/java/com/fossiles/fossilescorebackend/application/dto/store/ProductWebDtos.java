package com.fossiles.fossilescorebackend.application.dto.store;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** Administración de la ficha web de un producto (pantalla de Productos del ERP). */
public final class ProductWebDtos {

    private ProductWebDtos() {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ProductWebResponse {
        private Long productId;
        private Boolean published;
        private String webName;
        private String department;
        private String section;
        private String webGroup;
        private String description;
        private Integer sortOrder;
        private String legacyCode;
        private List<ImageResponse> images;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ImageResponse {
        private Long id;
        private Long colorId;
        private String colorName;
        private String url;
        private String thumbUrl;
        private Integer sortOrder;
        private String legacyRef;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ProductWebRequest {
        private Boolean published;

        @Size(max = 150, message = "El nombre web admite hasta 150 caracteres")
        private String webName;

        /** DAMAS, CABALLEROS o NINOS (se valida en el servicio, sin distinguir mayúsculas). */
        @Size(max = 20, message = "Departamento inválido")
        private String department;

        /** Slug [a-z0-9-]{1,40} (se valida en el servicio). */
        @Size(max = 40, message = "La sección admite hasta 40 caracteres")
        private String section;

        @Size(max = 80, message = "El grupo admite hasta 80 caracteres")
        private String webGroup;

        @Size(max = 5000, message = "La descripción admite hasta 5000 caracteres")
        private String description;

        @Min(value = 0, message = "El orden no puede ser negativo")
        @Max(value = 100000, message = "El orden es demasiado grande")
        private Integer sortOrder;

        @Size(max = 30, message = "El código anterior admite hasta 30 caracteres")
        private String legacyCode;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ImageOrderItem {
        @NotNull(message = "Falta el id de la imagen")
        private Long id;

        @NotNull(message = "Falta el orden de la imagen")
        @Min(value = 0, message = "El orden no puede ser negativo")
        @Max(value = 100000, message = "El orden es demasiado grande")
        private Integer sortOrder;
    }
}
