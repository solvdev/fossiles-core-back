package com.fossiles.fossilescorebackend.application.dto.request;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BomItemRequest {
    @NotNull(message = "Material ID is required")
    private Long materialId;

    @NotNull(message = "Quantity is required")
    @Positive(message = "Quantity must be positive")
    private BigDecimal quantity;

    private BigDecimal measurement;
    private String measurementUnit;

    /** Herraje que cambia según el color del producto: para ese color se usa otro material. */
    private List<ColorVariant> colorVariants;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ColorVariant {
        private Long colorId;
        private Long materialId;
        /** null = la misma cantidad de la línea. */
        private BigDecimal quantity;
    }
}