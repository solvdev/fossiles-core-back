package com.fossiles.fossilescorebackend.application.dto.response;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Historial de una orden de producción o de una venta en línea: en qué paso va, qué la detiene
 * y la línea de tiempo de quién hizo qué. Solo lectura.
 */
public record OrderHistoryResponse(
        Long productionOrderId,
        String orderCode,
        String orderType,
        Long onlineSaleId,
        String saleNumber,
        String customerName,
        String productSummary,
        /** DONE, STUCK, IN_PROGRESS o CANCELLED. */
        String status,
        String headline,
        String detail,
        /** Desde cuándo está en el paso actual (hora de Guatemala). */
        LocalDateTime since,
        int rejectedCount,
        List<Step> steps,
        List<Event> events
) {
    /** {@code state}: DONE, CURRENT, BLOCKED o TODO. */
    public record Step(String key, String label, String state) {
    }

    /**
     * {@code area}: VENTAS, PRODUCCION, MATERIALES, BODEGA u OTRO. {@code outcome}: OK, REJECTED
     * (el sistema no dejó) o UNKNOWN (registro anterior al historial, sin resultado guardado).
     * {@code count} agrupa intentos iguales seguidos.
     */
    public record Event(
            LocalDateTime at,
            String userName,
            String area,
            String title,
            String detail,
            String outcome,
            String reason,
            int count
    ) {
    }
}
