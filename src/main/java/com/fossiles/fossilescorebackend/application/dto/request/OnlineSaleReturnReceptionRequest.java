package com.fossiles.fossilescorebackend.application.dto.request;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/** Lo que bodega tiene en la mano al recibir el producto de un CAMBIO de venta en línea. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OnlineSaleReturnReceptionRequest {
    private List<Line> lines;
    private String notes;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Line {
        private Long lineId;
        /** Unidades que llegan ahora en buen estado: entran a Devoluciones. */
        private Integer goodQuantity;
        /** Unidades que llegan ahora dañadas o usadas: entran a Devoluciones no aptas. */
        private Integer damagedQuantity;
    }
}
