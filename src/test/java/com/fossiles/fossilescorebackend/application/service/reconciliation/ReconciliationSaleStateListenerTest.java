package com.fossiles.fossilescorebackend.application.service.reconciliation;

import com.fossiles.fossilescorebackend.application.event.OnlineSaleStateChangedEvent;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** El aviso llega después de guardar la venta, no llega si se deshizo, y un fallo de conciliación no la tumba. */
class ReconciliationSaleStateListenerTest {

    private static final OnlineSaleStateChangedEvent EVENT = OnlineSaleStateChangedEvent.of(List.of(5L), "anulación de venta");

    private final ReconciliationCaseService caseService = mock(ReconciliationCaseService.class);

    @EnableTransactionManagement
    static class Cfg {
    }

    static class NoopTx extends AbstractPlatformTransactionManager {
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object tx, TransactionDefinition d) { }
        @Override protected void doCommit(DefaultTransactionStatus s) { }
        @Override protected void doRollback(DefaultTransactionStatus s) { }
    }

    private AnnotationConfigApplicationContext context() {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.register(Cfg.class);
        ctx.registerBean(PlatformTransactionManager.class, NoopTx::new);
        ctx.registerBean(ReconciliationSaleStateListener.class, () -> new ReconciliationSaleStateListener(caseService));
        ctx.refresh();
        return ctx;
    }

    @Test
    void avisaSoloDespuesDeGuardar_yUnFalloDeConciliacionNoSeEscapa() {
        when(caseService.syncSales(any())).thenThrow(new IllegalStateException("sin conexión"));
        try (var ctx = context()) {
            TransactionTemplate tx = new TransactionTemplate(ctx.getBean(PlatformTransactionManager.class));
            assertThatCode(() -> tx.executeWithoutResult(s -> {
                ctx.publishEvent(EVENT);
                verifyNoInteractions(caseService);
            })).doesNotThrowAnyException();
            verify(caseService).syncSales(List.of(5L));
        }
    }

    @Test
    void siLaVentaSeDeshace_noAvisa_ySinTransaccionAvisaDeInmediato() {
        try (var ctx = context()) {
            new TransactionTemplate(ctx.getBean(PlatformTransactionManager.class)).executeWithoutResult(s -> {
                ctx.publishEvent(EVENT);
                s.setRollbackOnly();
            });
            verifyNoInteractions(caseService);
            ctx.publishEvent(EVENT);   // el libro guarda sin una transacción que lo envuelva
            verify(caseService).syncSales(List.of(5L));
        }
    }
}
