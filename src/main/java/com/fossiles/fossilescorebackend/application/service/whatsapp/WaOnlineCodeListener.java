package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.event.OnlineSaleDeletedEvent;
import com.fossiles.fossilescorebackend.application.event.OnlineSaleStateChangedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/** Devuelve el uso del código de cliente cuando su venta en línea se anula o se elimina. Corre después de guardar. */
@Slf4j
@Component
@RequiredArgsConstructor
public class WaOnlineCodeListener {

    private final WaOnlineCodeService onlineCodes;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onSaleStateChanged(OnlineSaleStateChangedEvent e) {
        try {
            onlineCodes.revertClosedSales(e);
        } catch (RuntimeException ex) {
            log.warn("Código de cliente: no se pudo revertir el uso de las ventas {}: {}", e.saleIds(), ex.getMessage());
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onSaleDeleted(OnlineSaleDeletedEvent e) {
        try {
            onlineCodes.revertDeletedSale(e);
        } catch (RuntimeException ex) {
            log.warn("Código de cliente: no se pudo revertir el uso de la venta {}: {}", e.saleId(), ex.getMessage());
        }
    }
}
