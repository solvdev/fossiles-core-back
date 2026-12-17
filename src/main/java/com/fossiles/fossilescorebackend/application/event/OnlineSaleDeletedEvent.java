package com.fossiles.fossilescorebackend.application.event;

/** Se eliminó una venta en línea (nunca movió inventario ni tuvo orden de producción). */
public record OnlineSaleDeletedEvent(long saleId) {
}
