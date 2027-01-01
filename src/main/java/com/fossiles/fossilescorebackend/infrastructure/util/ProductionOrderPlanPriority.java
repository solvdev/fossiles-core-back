package com.fossiles.fossilescorebackend.infrastructure.util;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductionOrderEntity;

import java.util.Comparator;
import java.util.Locale;
import java.util.Map;

/**
 * Cola de auto-plan: OPL (0) → OPCK (1) → resto FIFO.
 */
public final class ProductionOrderPlanPriority {

    public static final int OPL = 0;
    public static final int OPCK = 1;
    public static final int DEFAULT = 100;

    private ProductionOrderPlanPriority() {
    }

    public static int resolve(String orderType, String code) {
        if (ProductionPlanningConstants.isOnlineSaleOrder(orderType, code)) {
            return OPL;
        }
        if (isKioskClient(orderType, code)) {
            return OPCK;
        }
        return DEFAULT;
    }

    /** OPCK (cliente de kiosko): va con prioridad justo después de las ventas en línea. */
    public static boolean isKioskClient(String orderType, String code) {
        String t = orderType == null ? "" : orderType.trim().toUpperCase(Locale.ROOT);
        String c = code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
        return "CLIENTE_KIOSKO".equals(t) || c.startsWith("OPCK-");
    }

    /** OPL y OPCK: su lugar en la cola lo da el tipo; una prioridad manual no las mueve. */
    public static boolean hasReservedPriority(ProductionOrderEntity po) {
        return po != null && (ProductionPlanningConstants.isOnlineSaleOrder(po.getOrderType(), po.getCode())
                || isKioskClient(po.getOrderType(), po.getCode()));
    }

    public static void applyDefault(ProductionOrderEntity entity, String orderType) {
        if (entity == null) {
            return;
        }
        if (entity.getSchedulingPriority() != null) {
            return;
        }
        entity.setSchedulingPriority(resolve(orderType, entity.getCode()));
    }

    /** Prioridad con la que se ordena la OP: la propuesta, la guardada o la de su tipo. */
    public static int effective(ProductionOrderEntity po, Map<Long, Integer> overrides) {
        // OPL y OPCK van por su tipo aunque tengan guardada una prioridad manual (Armar el día la
        // guardaba también en las OPCK y las dejaba detrás de las OP que se marcaron antes).
        if (hasReservedPriority(po)) {
            return resolve(po.getOrderType(), po.getCode());
        }
        Integer proposed = overrides != null && po.getId() != null ? overrides.get(po.getId()) : null;
        if (proposed != null) {
            return proposed;
        }
        return po.getSchedulingPriority() != null
                ? po.getSchedulingPriority()
                : resolve(po.getOrderType(), po.getCode());
    }

    public static Comparator<ProductionOrderEntity> comparator() {
        return comparator(Map.of());
    }

    /**
     * Igual que {@link #comparator()} pero con prioridades manuales aún sin guardar
     * (id de OP → prioridad), que mandan sobre la guardada. No toca las entidades: la vista
     * previa de «Armar el día» ordena con lo que el jefe propone sin persistirlo.
     */
    public static Comparator<ProductionOrderEntity> comparator(Map<Long, Integer> overrides) {
        return Comparator
                .comparingInt((ProductionOrderEntity po) -> effective(po, overrides))
                .thenComparing(ProductionOrderEntity::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(ProductionOrderEntity::getId, Comparator.nullsLast(Comparator.naturalOrder()));
    }
}
