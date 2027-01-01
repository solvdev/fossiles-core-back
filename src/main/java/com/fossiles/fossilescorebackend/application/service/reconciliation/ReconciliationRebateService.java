package com.fossiles.fossilescorebackend.application.service.reconciliation;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.recon.Recon;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.recon.ReconCaseEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.recon.ReconReceiptApplicationEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.recon.ReconReceiptEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.OnlineSaleRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.recon.ReconCaseRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.recon.ReconReceiptApplicationRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.recon.ReconReceiptRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

import static com.fossiles.fossilescorebackend.application.service.reconciliation.ReconText.*;

/**
 * Ventas devueltas, anuladas o canceladas: no son una alerta, son una rebaja. Su caso se rebaja a Q0 (los pagos aplicados se
 * anulan solos y queda constancia en el historial), sale de la bandeja de diferencias y entra al lote de liquidación de su mes
 * como una fila «Devuelta»/«Anulada» con lo que era y lo que queda (Q0).
 */
@Service
@RequiredArgsConstructor
public class ReconciliationRebateService {

    private static final int CHUNK = 500;

    private final ReconCaseRepository caseRepository;
    private final OnlineSaleRepository saleRepository;
    private final ReconReceiptApplicationRepository applicationRepository;
    private final ReconReceiptRepository receiptRepository;
    private final ReconciliationLedgerService ledger;
    private final ReconciliationRecomputeService recompute;
    private final ReconEventService events;
    private final ReconActor actor;
    private final EffectiveSaleStatus effectiveStatus;

    /**
     * Pone los casos abiertos y sin lote de acuerdo con el estado efectivo de su venta: rebaja los que ya están devueltos,
     * anulados o cancelados y reincorpora las rebajas cuya venta dejó de estarlo. Lo excluido a mano no se toca. Devuelve cuántos cambió.
     */
    @Transactional
    public int syncSaleStates(Collection<ReconCaseEntity> cases) {
        List<ReconCaseEntity> open = cases.stream().filter(c -> !c.isClosed() && c.getBatchId() == null
                && (c.getExcludedReason() == null || isSaleStateRebate(c.getExcludedReason()))).toList();
        if (open.isEmpty()) return 0;
        Map<Long, OnlineSaleEntity> sales = saleRepository.findAllById(open.stream().map(ReconCaseEntity::getOnlineSaleId).toList()).stream()
                .collect(Collectors.toMap(OnlineSaleEntity::getId, s -> s));
        Map<Long, String> statuses = effectiveStatus.of(sales.values());
        int n = 0;
        for (ReconCaseEntity c : open) {
            String status = statuses.get(c.getOnlineSaleId());
            if (status == null) continue;
            boolean rebated = c.getExcludedReason() != null;
            if (EffectiveSaleStatus.isClosedSale(status)) {
                if (!rebated) {
                    rebate(c, status, null);
                } else if (!c.getExcludedReason().startsWith(SALE_STATE_EXCLUSION_PREFIX + status)) {
                    relabel(c, status);
                } else {
                    continue;
                }
            } else if (rebated) {
                reincorporate(c, status);
            } else {
                continue;
            }
            n++;
        }
        return n;
    }

    /** Como {@link #syncSaleStates}, pero deja igual los casos con pagos aplicados: anular un pago nunca pasa solo por abrir la pantalla. */
    @Transactional
    public int syncSaleStatesWithoutReceipts(Collection<ReconCaseEntity> cases) {
        List<Long> ids = cases.stream().filter(c -> !c.isClosed() && c.getBatchId() == null).map(ReconCaseEntity::getId).toList();
        Set<Long> paid = new HashSet<>();
        for (int i = 0; i < ids.size(); i += CHUNK) {
            applicationRepository.findByCaseIdInAndStatus(ids.subList(i, Math.min(ids.size(), i + CHUNK)), Recon.RowStatus.ACTIVE)
                    .forEach(a -> paid.add(a.getCaseId()));
        }
        return syncSaleStates(cases.stream().filter(c -> !paid.contains(c.getId())).toList());
    }

    /** La rebaja sigue, pero por otro motivo (por ejemplo era devolución y ahora está anulada). */
    private void relabel(ReconCaseEntity c, String status) {
        String before = c.getExcludedReason();
        c.setExcludedReason(SALE_STATE_EXCLUSION_PREFIX + status);
        c.setUpdatedBy(actor.id());
        caseRepository.save(c);
        events.record(c.getId(), null, "REBAJA_ESTADO_CAMBIADO", c.getStatus(), c.getStatus(), Map.of("antes", before, "ahora", c.getExcludedReason()));
    }

    /** La venta dejó de estar anulada o devuelta: vuelve a conciliarse. Los pagos que anuló la rebaja no se reviven, se registran de nuevo. */
    private void reincorporate(ReconCaseEntity c, String status) {
        Recon.Status from = c.getStatus();
        c.setExcludedReason(null);
        c.setUpdatedBy(actor.id());
        recompute.recompute(c);
        if (ledger.balance(c.getId()).signum() == 0) ledger.postCharge(c);
        events.record(c.getId(), null, "REINCORPORADO", from, c.getStatus(),
                Map.of("motivo", "La venta ya no está devuelta ni anulada (estado " + status + ")", "automatico", true));
    }

    /**
     * Rebaja un caso a Q0: anula sus pagos (y el fondo si se capturó a mano; uno importado queda libre para la venta correcta),
     * reversa el cargo y lo deja excluido con el estado de la venta, que es lo que lo marca como rebaja.
     */
    @Transactional
    public void rebate(ReconCaseEntity c, String saleStatus, String note) {
        if (c.isClosed() || c.getBatchId() != null || isSaleStateRebate(c.getExcludedReason())) return;   // ya rebajado: no se repite
        String status = blank(saleStatus) ? "DEVOLUCION" : saleStatus.trim().toUpperCase(Locale.ROOT);
        String why = "Venta en " + status + ": el pago se anula automáticamente (rebaja a Q0)";
        LocalDateTime now = LocalDateTime.now();
        Long userId = actor.id();
        BigDecimal voided = BigDecimal.ZERO;
        for (ReconReceiptApplicationEntity a : applicationRepository.findByCaseIdAndStatus(c.getId(), Recon.RowStatus.ACTIVE)) {
            a.setStatus(Recon.RowStatus.VOID);
            a.setVoidReason(why);
            a.setVoidedAt(now);
            a.setVoidedBy(userId);
            applicationRepository.save(a);
            voided = voided.add(money(a.getAmountApplied()));
            events.record(c.getId(), null, "APLICACION_ANULADA", c.getStatus(), c.getStatus(),
                    Map.of("fondo", a.getReceiptId(), "monto", money(a.getAmountApplied()).toPlainString(), "motivo", why, "automatico", true));
            ReconReceiptEntity r = receiptRepository.findById(a.getReceiptId()).orElse(null);
            if (r != null && r.getStatus() == Recon.RowStatus.ACTIVE && r.getImportFileId() == null
                    && applicationRepository.findByReceiptIdAndStatus(r.getId(), Recon.RowStatus.ACTIVE).isEmpty()) {
                r.setStatus(Recon.RowStatus.VOID);
                r.setVoidReason(why);
                r.setVoidedAt(now);
                r.setVoidedBy(userId);
                receiptRepository.save(r);
                events.record(null, null, "FONDO_ANULADO", null, null, Map.of("fondo", r.getId(), "motivo", why, "automatico", true));
            }
        }
        applicationRepository.flush();
        Recon.Status from = c.getStatus();
        String reason = SALE_STATE_EXCLUSION_PREFIX + status + (blank(note) ? "" : " · " + note.trim());
        c.setExcludedReason(reason.length() > 300 ? reason.substring(0, 300) : reason);
        c.setUpdatedBy(userId);
        ledger.reverseCharges(c, "Rebaja: venta en " + status);
        recompute.recompute(c);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("estado", status);
        payload.put("era", money(c.getExpectedAmount()).toPlainString());
        payload.put("pagoAnulado", voided.toPlainString());
        if (!blank(note)) payload.put("nota", note.trim());
        events.record(c.getId(), null, "REBAJADO", from, c.getStatus(), payload);
    }

    /**
     * Para armar un lote: primero rebaja lo devuelto/anulado de esos meses que siga abierto y devuelve las rebajas sin lote, que
     * entran al lote junto con lo conciliado (así el reporte final dice qué se devolvió o anuló).
     */
    @Transactional
    public List<ReconCaseEntity> rebatesForMonths(LocalDate anyFrom, LocalDate anyTo) {
        LocalDate from = anyFrom.withDayOfMonth(1);
        LocalDate to = anyTo.withDayOfMonth(anyTo.lengthOfMonth());
        List<ReconCaseEntity> inRange = caseRepository.findBySaleDateBetween(from, to);
        syncSaleStates(inRange);
        return inRange.stream().filter(c -> !c.isClosed() && c.getBatchId() == null && isSaleStateRebate(c.getExcludedReason())).toList();
    }
}
