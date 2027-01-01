package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LeatherCostHistoryEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LeatherInventoryEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LeatherMovementEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.LeatherCostHistoryRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.LeatherInventoryRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.LeatherMovementRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;

/**
 * Promedio móvil del cuero. Quien llama ya está en una transacción y debe bloquear la fila de
 * {@code leather_inventory} con {@link LeatherInventoryRepository#findByMaterialIdForUpdate}.
 *
 * <p>El costo unitario de {@code material} se copia desde el promedio (a 4 decimales, que es la escala
 * de esa columna) para que el kardex de materiales no se quede con el promedio de la lista. Si el
 * promedio vuelve a null, el costo del material también se limpia.
 */
@Service
@RequiredArgsConstructor
public class LeatherAverageCostService {

    private static final BigDecimal ZERO = BigDecimal.ZERO;

    private final LeatherInventoryRepository inventoryRepository;
    private final LeatherMovementRepository movementRepository;
    private final LeatherCostHistoryRepository historyRepository;
    private final NamedParameterJdbcTemplate jdbc;

    /** Bloquea el saldo. Si el cuero todavía no tiene fila, la crea y la vuelve a bloquear. */
    public LeatherInventoryEntity lockOrCreate(Long materialId) throws BusinessException {
        return inventoryRepository.findByMaterialIdForUpdate(materialId).orElseGet(() -> {
            LeatherInventoryEntity created = new LeatherInventoryEntity();
            created.setMaterialId(materialId);
            inventoryRepository.saveAndFlush(created);
            return inventoryRepository.findByMaterialIdForUpdate(materialId).orElseThrow(
                    () -> new IllegalStateException("No se pudo abrir el inventario de cuero " + materialId));
        });
    }

    public record Inbound(BigDecimal qtyBefore, BigDecimal avgBefore, BigDecimal qtyAfter, BigDecimal avgAfter,
                          BigDecimal landed) {
    }

    /** No modifica el saldo: solo calcula el promedio que dejaría esta entrada. */
    public Inbound quoteInbound(BigDecimal qtyOnHand, BigDecimal currentAvg, BigDecimal qtyIn, BigDecimal landed) {
        BigDecimal qtyBefore = nz(qtyOnHand);
        BigDecimal cost = LeatherMovingAverage.scale(landed);
        BigDecimal avgAfter = LeatherMovingAverage.next(qtyBefore, currentAvg, qtyIn, cost);
        return new Inbound(qtyBefore, currentAvg, qtyBefore.add(qtyIn), avgAfter, cost);
    }

    /** Aplica una entrada ya guardada: mueve el saldo, el promedio y deja la fila RECEPTION. */
    public void commitReception(LeatherInventoryEntity inventory, Inbound inbound, BigDecimal qtyIn, Long movementId) {
        inventory.setQuantityAvailable(inbound.qtyAfter());
        inventory.setTotalReceived(nz(inventory.getTotalReceived()).add(qtyIn));
        inventory.setAvgCost(inbound.avgAfter());
        inventory.setAvgCostUpdatedAt(GuatemalaDateTime.now());
        inventoryRepository.save(inventory);
        historyRepository.save(history(inventory.getMaterialId(), movementId, inbound.qtyBefore(), inbound.avgBefore(),
                qtyIn, inbound.landed(), inbound.qtyAfter(), inbound.avgAfter(),
                LeatherCostHistoryEntity.SOURCE_RECEPTION));
        syncMaterial(inventory.getMaterialId(), inbound.avgAfter());
    }

    /**
     * Corrige cantidad o costo de una entrada solo si es el último movimiento del cuero.
     * Recalcula desde {@code qty_before}/{@code avg_before} de su historial y actualiza esa misma fila.
     */
    public void repriceLatestReception(LeatherMovementEntity movement, BigDecimal newQty, BigDecimal newCost)
            throws BusinessException {
        assertLatest(movement, "No se puede corregir el costo ni la cantidad de esta entrada: ya hay movimientos "
                + "posteriores de este cuero. Solo se puede corregir la entrada más reciente.");
        LeatherCostHistoryEntity row = receptionHistory(movement,
                "No se puede corregir esta entrada: no tiene historial de costo promedio.");
        LeatherInventoryEntity inventory = inventoryRepository.findByMaterialIdForUpdate(movement.getMaterialId())
                .orElseThrow(() -> new BusinessException("No se encontró inventario para este material."));

        BigDecimal qtyBefore = nz(row.getQtyBefore());
        Inbound inbound = quoteInbound(qtyBefore, row.getAvgBefore(), newQty, newCost);
        BigDecimal oldQty = nz(movement.getQuantity());
        BigDecimal newAvailable = nz(inventory.getQuantityAvailable()).subtract(oldQty).add(newQty);
        if (newAvailable.signum() < 0 && nz(inventory.getQuantityAvailable()).signum() >= 0) {
            throw new BusinessException("No se puede corregir la entrada: la existencia quedaría negativa.");
        }
        inventory.setQuantityAvailable(newAvailable);
        inventory.setTotalReceived(nz(inventory.getTotalReceived()).subtract(oldQty).add(newQty));
        inventory.setAvgCost(inbound.avgAfter());
        inventory.setAvgCostUpdatedAt(GuatemalaDateTime.now());
        inventoryRepository.save(inventory);

        movement.setQuantity(newQty);
        movement.setUnitCost(newCost.setScale(4, RoundingMode.HALF_UP));
        movement.setTotalCost(newCost.setScale(4, RoundingMode.HALF_UP).multiply(newQty).setScale(2, RoundingMode.HALF_UP));
        movement.setBalanceAfter(newAvailable);

        row.setQtyIn(newQty);
        row.setLandedUnitCost(inbound.landed());
        row.setQtyAfter(inbound.qtyAfter());
        row.setAvgAfter(inbound.avgAfter());
        historyRepository.save(row);
        syncMaterial(movement.getMaterialId(), inbound.avgAfter());
    }

    /**
     * Anula una entrada solo si es el último movimiento: devuelve el promedio a {@code avg_before}
     * y borra su fila de historial (el movimiento queda ANULADO como constancia).
     */
    public void revertLatestReception(LeatherMovementEntity movement) throws BusinessException {
        assertLatest(movement, "No se puede anular esta entrada: ya hay movimientos posteriores de este cuero. "
                + "Anule primero lo que se registró después.");
        LeatherCostHistoryEntity row = receptionHistory(movement,
                "No se puede anular esta entrada: no tiene historial de costo promedio para restaurar el promedio anterior.");
        LeatherInventoryEntity inventory = inventoryRepository.findByMaterialIdForUpdate(movement.getMaterialId())
                .orElseThrow(() -> new BusinessException("No se encontró inventario para este material."));
        inventory.setAvgCost(row.getAvgBefore());
        inventory.setAvgCostUpdatedAt(GuatemalaDateTime.now());
        inventoryRepository.save(inventory);
        historyRepository.delete(row);
        syncMaterial(movement.getMaterialId(), row.getAvgBefore());
    }

    /**
     * Una salida anulada reingresa al promedio con el costo que se le estampó. Si esa salida no tenía
     * costo (movimientos anteriores a este cambio, que no se reescriben), el promedio no se mueve.
     * {@code qtyBefore} es la existencia antes de sumar la devolución; el saldo ya debe incluirla.
     */
    public void recordDeliveryCancel(LeatherInventoryEntity inventory, BigDecimal qtyBefore, BigDecimal qtyIn,
                                     BigDecimal stampedUnitCost, Long reversalMovementId) {
        BigDecimal avgBefore = inventory.getAvgCost();
        BigDecimal landed = stampedUnitCost != null && stampedUnitCost.signum() > 0
                ? LeatherMovingAverage.scale(stampedUnitCost) : null;
        BigDecimal avgAfter = avgBefore;
        if (landed != null) {
            avgAfter = LeatherMovingAverage.next(nz(qtyBefore), avgBefore, qtyIn, landed);
            inventory.setAvgCost(avgAfter);
            inventory.setAvgCostUpdatedAt(GuatemalaDateTime.now());
            inventoryRepository.save(inventory);
            syncMaterial(inventory.getMaterialId(), avgAfter);
        }
        historyRepository.save(history(inventory.getMaterialId(), reversalMovementId, nz(qtyBefore), avgBefore, qtyIn,
                landed, nz(inventory.getQuantityAvailable()), avgAfter, LeatherCostHistoryEntity.SOURCE_DELIVERY_CANCEL));
    }

    /** Costo que se estampa en una salida. La columna del movimiento es escala 4; el promedio vive a 6. */
    public static BigDecimal stamp(BigDecimal avgCost) {
        return avgCost == null ? null : avgCost.setScale(4, RoundingMode.HALF_UP);
    }

    private void assertLatest(LeatherMovementEntity movement, String message) throws BusinessException {
        if (movementRepository.existsByMaterialIdAndIdGreaterThan(movement.getMaterialId(), movement.getId())) {
            throw new BusinessException(message);
        }
    }

    private LeatherCostHistoryEntity receptionHistory(LeatherMovementEntity movement, String missing) throws BusinessException {
        return historyRepository.findByMovementId(movement.getId())
                .filter(row -> LeatherCostHistoryEntity.SOURCE_RECEPTION.equals(row.getSource()))
                .orElseThrow(() -> new BusinessException(missing));
    }

    private LeatherCostHistoryEntity history(Long materialId, Long movementId, BigDecimal qtyBefore, BigDecimal avgBefore,
                                             BigDecimal qtyIn, BigDecimal landed, BigDecimal qtyAfter, BigDecimal avgAfter,
                                             String source) {
        return LeatherCostHistoryEntity.builder()
                .materialId(materialId)
                .movementId(movementId)
                .qtyBefore(qtyBefore)
                .avgBefore(avgBefore == null ? null : LeatherMovingAverage.scale(avgBefore))
                .qtyIn(qtyIn)
                .landedUnitCost(landed)
                .qtyAfter(qtyAfter)
                .avgAfter(avgAfter == null ? null : LeatherMovingAverage.scale(avgAfter))
                .source(source)
                .createdAt(GuatemalaDateTime.now())
                .build();
    }

    private void syncMaterial(Long materialId, BigDecimal avg) {
        Timestamp now = Timestamp.valueOf(GuatemalaDateTime.now());
        if (avg == null) {
            jdbc.update("UPDATE material SET unit_cost = NULL, updated_at = :now WHERE id = :id",
                    new MapSqlParameterSource("now", now).addValue("id", materialId));
            return;
        }
        BigDecimal price = avg.setScale(4, RoundingMode.HALF_UP);
        jdbc.update("""
                UPDATE material
                SET unit_cost = :price,
                    purchase_price = CASE WHEN purchase_quantity IS NOT NULL AND purchase_quantity > 0
                                          THEN ROUND(:price * purchase_quantity, 2)
                                          ELSE purchase_price END,
                    updated_at = :now
                WHERE id = :id
                """, new MapSqlParameterSource("price", price).addValue("now", now).addValue("id", materialId));
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? ZERO : value;
    }
}
