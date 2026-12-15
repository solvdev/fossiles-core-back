package com.fossiles.fossilescorebackend.application.service.reconciliation;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleAccountingEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.OnlineSaleAccountingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.*;

import static com.fossiles.fossilescorebackend.application.service.reconciliation.ReconText.CLOSED_SALE_STATUS;
import static com.fossiles.fossilescorebackend.application.service.reconciliation.ReconText.blank;

/**
 * Estado con el que la conciliación trata una venta. Contabilidad corrige el estado en el libro sin tocar la venta, así que
 * una venta anulada solo en el libro sigue «PENDIENTE» en Ventas en línea: aquí se juntan los dos en uno solo.
 */
@Component
@RequiredArgsConstructor
public class EffectiveSaleStatus {

    private static final int CHUNK = 500;
    /** El libro la usa para clasificar (venta con cambio de producto); no dice si la venta salió o se anuló. */
    private static final String EXCHANGE = "CAMBIO";

    private final OnlineSaleAccountingRepository accountingRepository;

    /**
     * Devuelta, anulada o cancelada en cualquiera de los dos lados gana siempre (nunca se cobra una venta anulada); si no, manda
     * el libro, y sin corrección del libro queda el estado de la venta.
     */
    public static String resolve(String saleStatus, String ledgerStatus) {
        String sale = clean(saleStatus);
        String ledger = clean(ledgerStatus);
        if (ledger != null && CLOSED_SALE_STATUS.contains(ledger)) return ledger;
        if (sale != null && CLOSED_SALE_STATUS.contains(sale)) return sale;
        return ledger == null || EXCHANGE.equals(ledger) ? sale : ledger;
    }

    public static boolean isClosedSale(String effective) {
        return effective != null && CLOSED_SALE_STATUS.contains(effective);
    }

    /** Estado efectivo por id de venta. Una venta sin estado en ningún lado no aparece en el mapa. */
    public Map<Long, String> of(Collection<OnlineSaleEntity> sales) {
        Map<Long, String> ledger = new HashMap<>();
        List<Long> ids = sales.stream().map(OnlineSaleEntity::getId).toList();
        for (int i = 0; i < ids.size(); i += CHUNK) {
            for (OnlineSaleAccountingEntity a : accountingRepository.findByOnlineSaleIdIn(ids.subList(i, Math.min(ids.size(), i + CHUNK)))) {
                ledger.put(a.getOnlineSaleId(), a.getStatus());
            }
        }
        Map<Long, String> out = new HashMap<>();
        for (OnlineSaleEntity s : sales) {
            String status = resolve(s.getStatus(), ledger.get(s.getId()));
            if (status != null) out.put(s.getId(), status);
        }
        return out;
    }

    private static String clean(String v) {
        return blank(v) ? null : v.trim().toUpperCase(Locale.ROOT);
    }
}
