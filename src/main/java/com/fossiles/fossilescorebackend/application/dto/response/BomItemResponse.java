package com.fossiles.fossilescorebackend.application.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.List;
import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BomItemResponse {
    private Long id;
    private Long bomId;
    private Long materialId;
    private BigDecimal quantity;
    private BigDecimal measurement;
    private String measurementUnit;
    private BigDecimal itemCost;
    private LocalDateTime createdAt;
    private Long createdBy;
    private LocalDateTime updatedAt;
    private Long updatedBy;

    /** Herraje que cambia según el color del producto. */
    private List<ColorVariant> colorVariants;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ColorVariant {
        private Long colorId;
        private String colorName;
        private Long materialId;
        private String materialSku;
        private String materialName;
        private BigDecimal quantity;
    }
}