package com.fossiles.fossilescorebackend.application.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Qué pasa con el producto si se anula una venta en línea: qué salió de bodega, qué se produjo
 * y qué no. Lo que existe físicamente regresa a la bodega que elija quien anula (PT o Devoluciones).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OnlineSaleVoidPreviewResponse {

    public static final String DEST_RETURNS = "DEVOLUCIONES";
    public static final String DEST_FINISHED_GOODS = "PT";

    /** Salió de una bodega (preparación o despacho) y no ha regresado. */
    public static final String SITUATION_OUT_OF_WAREHOUSE = "SALIO_DE_BODEGA";
    /** Pieza de la OPL recibida en Bodega PT, sin despachar. */
    public static final String SITUATION_IN_FINISHED_GOODS = "EN_BODEGA_PT";
    /** Pieza de la OPL ya recibida en Devoluciones: no se mueve. */
    public static final String SITUATION_IN_RETURNS = "EN_DEVOLUCIONES";
    /** Producción la terminó pero Bodega no la ha recibido. */
    public static final String SITUATION_PRODUCED_NOT_RECEIVED = "PRODUCIDO_SIN_RECIBIR";
    /** Está en la OPL pero aún no se produce. */
    public static final String SITUATION_NOT_PRODUCED = "NO_PRODUCIDO";
    /** No salió de bodega ni se mandó a producción. */
    public static final String SITUATION_NO_MOVEMENT = "SIN_MOVIMIENTO";

    private Long saleId;
    private String saleNumber;
    private String status;
    private boolean canVoid;
    private String blockReason;
    /** Hay piezas físicas que regresan: se debe elegir PT o Devoluciones. */
    private boolean requiresDestination;
    private String defaultDestination;
    /** Piezas que regresan a la bodega elegida. */
    private int unitsToReturn;
    /** Piezas de la OPL que aún no se producen (no mueven inventario). */
    private int unitsNotProduced;
    private String summary;
    private List<Line> lines;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Line {
        private String productCode;
        private String productName;
        private String colorName;
        private String size;
        private int quantity;
        private String situation;
        /** Bodega de donde salió u OPL que la produce. */
        private String source;
        /** Se mueve a la bodega elegida al anular. */
        private boolean returnsToWarehouse;
        private String detail;
    }
}
