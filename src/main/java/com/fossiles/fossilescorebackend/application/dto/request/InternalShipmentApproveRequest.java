package com.fossiles.fossilescorebackend.application.dto.request;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * Bodega de salida elegida por Contabilidad al autorizar un envío interno (opcional: sin ella sale de Devoluciones)
 * y, en solicitudes de externos, el pago recibido.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class InternalShipmentApproveRequest {
    private List<LineSource> lines;

    /** EXTERNO: forma de pago con la que pagó (EFECTIVO, DEPOSITO, TRANSFERENCIA o TARJETA). Obligatoria. */
    private String paymentMethod;

    /** EXTERNO: boleta, autorización o referencia; obligatoria salvo en efectivo. */
    private String paymentReference;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LineSource {
        private Long productId;
        private Long colorId;
        private String size;
        /** DEVOLUCIONES, BODEGA_PT o AMBAS (Devoluciones primero y el resto de Bodega PT). */
        private String source;
    }
}
