package com.fossiles.fossilescorebackend.application.event;

import java.util.Collection;
import java.util.List;

/** Cambió el estado de ventas en línea (en la venta o en el libro contable): anulada, devuelta, envío anulado, corrección… */
public record OnlineSaleStateChangedEvent(List<Long> saleIds, String source) {

    public static OnlineSaleStateChangedEvent of(Collection<Long> saleIds, String source) {
        return new OnlineSaleStateChangedEvent(List.copyOf(saleIds), source);
    }
}
