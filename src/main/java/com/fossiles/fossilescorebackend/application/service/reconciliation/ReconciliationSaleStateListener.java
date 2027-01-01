package com.fossiles.fossilescorebackend.application.service.reconciliation;

import com.fossiles.fossilescorebackend.application.event.OnlineSaleStateChangedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Lleva a conciliación los cambios de estado hechos en Ventas en línea o en el libro. Corre después de guardar y en su propia
 * transacción: si conciliación falla, la venta ya quedó guardada y el caso se pone al día al abrir el período o al revalidar.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReconciliationSaleStateListener {

    private final ReconciliationCaseService caseService;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onSaleStateChanged(OnlineSaleStateChangedEvent e) {
        try {
            caseService.syncSales(e.saleIds());
        } catch (RuntimeException ex) {
            log.warn("Conciliación no se pudo poner al día con {} para las ventas {}: {}", e.source(), e.saleIds(), ex.getMessage(), ex);
        }
    }
}
