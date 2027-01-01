package com.fossiles.fossilescorebackend.application.dto.request;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;

/** Vale de requisición de cuero que registra Materiales: quién recibe y qué productos de qué tareas. */
@Data
public class LeatherRequisitionRequest {

    /** Nombre de quien recibe el cuero (troquelador o encargado de mesa). Obligatorio. */
    private String receivedBy;

    private String observations;

    private List<Line> lines;

    @Data
    public static class Line {
        private Long taskId;
        private Long taskItemId;
        /** Null = lo exacto de la receta. Otra cantidad pide motivo. */
        private BigDecimal actualFt2;
        private String reason;
        /** Solo para productos sin receta: el cuero que se entrega. */
        private Long manualMaterialId;
    }
}
