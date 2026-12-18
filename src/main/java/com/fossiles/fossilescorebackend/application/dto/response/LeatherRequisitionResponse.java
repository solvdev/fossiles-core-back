package com.fossiles.fossilescorebackend.application.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/** Vale de requisición de cuero ya registrado (para imprimir o reimprimir). */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LeatherRequisitionResponse {
    private Long id;
    private String code;
    private String receivedBy;
    private String deliveredBy;
    private String observations;
    private LocalDateTime createdAt;
    private List<Line> lines;
    /** Pies² entregados por tipo de cuero (solo salidas activas). */
    private List<Total> totals;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Line {
        private Long movementId;
        private Long taskId;
        private String taskCode;
        private String productionOrderCode;
        private Integer desk;
        private Long taskItemId;
        private String productCode;
        private String productName;
        private String colorName;
        private Integer quantity;
        private Long materialId;
        private String materialName;
        private BigDecimal expectedFt2;
        private BigDecimal deliveredFt2;
        /** Por qué no hubo salida (no lleva cuero, cubierto por OP, motivo de cero) o el motivo del ajuste. */
        private String note;
        /** ACTIVA, ANULADA o SIN_SALIDA. */
        private String status;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Total {
        private Long materialId;
        private String materialName;
        private BigDecimal ft2;
    }
}
