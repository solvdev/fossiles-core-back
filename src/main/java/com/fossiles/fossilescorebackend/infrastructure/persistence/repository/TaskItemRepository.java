package com.fossiles.fossilescorebackend.infrastructure.persistence.repository;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskItemEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Repository
public interface TaskItemRepository extends JpaRepository<TaskItemEntity, Long> {
    List<TaskItemEntity> findByTaskId(Long taskId);
    List<TaskItemEntity> findByTaskIdIn(List<Long> taskIds);
    boolean existsByProductionOrderItemId(Long productionOrderItemId);

    /**
     * Cantidad ya cubierta por tareas (no CANCELLED) por ítem de OP — base del modelo
     * de "cantidad restante" del organizador. Theta-join porque TaskItemEntity no mapea
     * relación JPA con TaskEntity.
     */
    @Query("""
            SELECT ti.productionOrderItemId, COALESCE(SUM(ti.quantity), 0)
            FROM TaskItemEntity ti, TaskEntity t
            WHERE t.id = ti.taskId
              AND ti.productionOrderItemId IN :itemIds
              AND t.status <> 'CANCELLED'
            GROUP BY ti.productionOrderItemId
            """)
    List<Object[]> sumAssignedQuantityByItemIds(@Param("itemIds") Collection<Long> itemIds);

    default Map<Long, Integer> assignedQuantityMap(Collection<Long> itemIds) {
        Map<Long, Integer> out = new HashMap<>();
        if (itemIds == null || itemIds.isEmpty()) {
            return out;
        }
        for (Object[] row : sumAssignedQuantityByItemIds(itemIds)) {
            Long itemId = (Long) row[0];
            Number sum = (Number) row[1];
            if (itemId != null && sum != null) {
                out.put(itemId, sum.intValue());
            }
        }
        return out;
    }
    @Query("""
            SELECT ti.productionOrderItemId, t.id, t.code, t.desk, t.scheduledDate, ti.quantity, t.status, ti.id
            FROM TaskItemEntity ti, TaskEntity t
            WHERE t.id = ti.taskId
              AND ti.productionOrderItemId IN :itemIds
              AND t.status <> 'CANCELLED'
            ORDER BY ti.productionOrderItemId ASC, t.scheduledDate ASC NULLS LAST, t.id ASC
            """)
    List<Object[]> findAssignmentRowsByItemIds(@Param("itemIds") Collection<Long> itemIds);

    default Map<Long, List<Object[]>> assignmentRowsByItemId(Collection<Long> itemIds) {
        Map<Long, List<Object[]>> out = new HashMap<>();
        if (itemIds == null || itemIds.isEmpty()) {
            return out;
        }
        for (Object[] row : findAssignmentRowsByItemIds(itemIds)) {
            Long itemId = (Long) row[0];
            if (itemId == null) {
                continue;
            }
            out.computeIfAbsent(itemId, k -> new ArrayList<>()).add(row);
        }
        return out;
    }

    /**
     * Avance de cuero por línea de OP: [productionOrderItemId, cantidad, estado tarea,
     * cuero entregado (tarea), cuero entregado (línea)]. Sin tareas canceladas.
     */
    @Query("""
            SELECT ti.productionOrderItemId, ti.quantity, t.status, t.leatherDelivered, ti.leatherDelivered
            FROM TaskItemEntity ti, TaskEntity t
            WHERE t.id = ti.taskId
              AND ti.productionOrderItemId IN :itemIds
              AND t.status <> 'CANCELLED'
            """)
    List<Object[]> findLeatherProgressRowsByItemIds(@Param("itemIds") Collection<Long> itemIds);

    boolean existsByProductionOrderItemIdAndDaySaleExtraTrue(Long productionOrderItemId);
    List<TaskItemEntity> findByProductionOrderItemIdInAndDaySaleExtraTrue(List<Long> productionOrderItemIds);
    List<TaskItemEntity> findByDaySaleExtraTrue();

    @Query("SELECT DISTINCT t.taskId FROM TaskItemEntity t WHERE t.productionOrderItemId IN :productionOrderItemIds")
    List<Long> findDistinctTaskIdsByProductionOrderItemIdIn(@Param("productionOrderItemIds") List<Long> productionOrderItemIds);

    @Query("""
            SELECT ti.taskId, poi.productionOrderId
            FROM TaskItemEntity ti, ProductionOrderItemEntity poi
            WHERE ti.productionOrderItemId = poi.id
              AND poi.productionOrderId IN :orderIds
            """)
    List<Object[]> findTaskLinksByProductionOrderIdIn(@Param("orderIds") Collection<Long> orderIds);

    /**
     * Tareas que trabajan productos de la orden como línea propia (no extra OPL), aunque su OP
     * base sea otra: las tareas consolidadas de OPV de Luis Felipe.
     */
    @Query("""
            SELECT DISTINCT ti.taskId
            FROM TaskItemEntity ti, ProductionOrderItemEntity poi
            WHERE ti.productionOrderItemId = poi.id
              AND poi.productionOrderId = :orderId
              AND (ti.daySaleExtra IS NULL OR ti.daySaleExtra = false)
            """)
    List<Long> findBaseLineTaskIdsByProductionOrderId(@Param("orderId") Long orderId);

    /** Órdenes de las líneas propias (no extra OPL) de una tarea. */
    @Query("""
            SELECT DISTINCT poi.productionOrderId
            FROM TaskItemEntity ti, ProductionOrderItemEntity poi
            WHERE ti.productionOrderItemId = poi.id
              AND ti.taskId = :taskId
              AND (ti.daySaleExtra IS NULL OR ti.daySaleExtra = false)
            """)
    List<Long> findBaseLineOrderIdsByTaskId(@Param("taskId") Long taskId);

    /**
     * Líneas de OP citadas por un {@code task_item} cuya tarea no está cancelada.
     * Si la tarea ya no existe, la cita sigue contando: borrar la línea la dejaría huérfana.
     * No cuenta la tarea de entrega de materiales de cinchos: esa no es producción.
     */
    default List<Long> findNonCancelledItemIds(Collection<Long> itemIds) {
        return findNonCancelledItemIdsExceptNote(itemIds, CINCHO_MATERIALS_TASK_NOTE);
    }

    @Query("""
            SELECT DISTINCT ti.productionOrderItemId
            FROM TaskItemEntity ti
            WHERE ti.productionOrderItemId IN :itemIds
              AND NOT EXISTS (
                SELECT 1 FROM TaskEntity t
                WHERE t.id = ti.taskId
                  AND (t.status = 'CANCELLED' OR t.observations = :note)
              )
            """)
    List<Long> findNonCancelledItemIdsExceptNote(
            @Param("itemIds") Collection<Long> itemIds, @Param("note") String note);

    /**
     * Igual que {@link #assignedQuantityMap}, pero sin la tarea de entrega de materiales de cinchos:
     * lo que de verdad está asignado a producción.
     */
    default Map<Long, Integer> productionAssignedQuantityMap(Collection<Long> itemIds) {
        Map<Long, Integer> out = new HashMap<>();
        if (itemIds == null || itemIds.isEmpty()) {
            return out;
        }
        for (Object[] row : sumAssignedQuantityByItemIdsExceptNote(itemIds, CINCHO_MATERIALS_TASK_NOTE)) {
            Long itemId = (Long) row[0];
            Number sum = (Number) row[1];
            if (itemId != null && sum != null) {
                out.put(itemId, sum.intValue());
            }
        }
        return out;
    }

    @Query("""
            SELECT ti.productionOrderItemId, COALESCE(SUM(ti.quantity), 0)
            FROM TaskItemEntity ti, TaskEntity t
            WHERE t.id = ti.taskId
              AND ti.productionOrderItemId IN :itemIds
              AND t.status <> 'CANCELLED'
              AND (t.observations IS NULL OR t.observations <> :note)
            GROUP BY ti.productionOrderItemId
            """)
    List<Object[]> sumAssignedQuantityByItemIdsExceptNote(
            @Param("itemIds") Collection<Long> itemIds, @Param("note") String note);

    /**
     * Líneas de OP a las que ya se les entregaron materiales en una tarea no cancelada: el
     * {@code task_item} está marcado como entregado (y su producto sí lleva materiales) o tiene
     * al menos un material marcado.
     */
    @Query("""
            SELECT DISTINCT ti.productionOrderItemId
            FROM TaskItemEntity ti, TaskEntity t
            WHERE t.id = ti.taskId
              AND ti.productionOrderItemId IN :itemIds
              AND t.status <> 'CANCELLED'
              AND (
                EXISTS (
                  SELECT 1 FROM TaskItemMaterialPickEntity p
                  WHERE p.taskItemId = ti.id AND p.picked = true
                )
                OR (
                  ti.materialsDelivered = true
                  AND NOT EXISTS (
                    SELECT 1 FROM ProductEntity pr
                    WHERE pr.id = ti.productId AND pr.requiresMaterials = false
                  )
                )
              )
            """)
    List<Long> findItemIdsWithDeliveredMaterials(@Param("itemIds") Collection<Long> itemIds);

    /** Tarea de entrega de materiales de una OP cincho. */
    String CINCHO_MATERIALS_TASK_NOTE = TaskEntity.CINCHO_MATERIALS_TASK_NOTE;

    /** Productos de tarea que trabajan líneas propias de la orden, estén en la tarea que estén (consolidadas incluidas). */
    @Query("""
            SELECT ti
            FROM TaskItemEntity ti, ProductionOrderItemEntity poi
            WHERE ti.productionOrderItemId = poi.id
              AND poi.productionOrderId = :orderId
              AND (ti.daySaleExtra IS NULL OR ti.daySaleExtra = false)
            """)
    List<TaskItemEntity> findBaseLineItemsByProductionOrderId(@Param("orderId") Long orderId);

    @Modifying
    @Transactional
    @Query("DELETE FROM TaskItemEntity t WHERE t.taskId = :taskId")
    void deleteByTaskId(@Param("taskId") Long taskId);

    @Modifying
    @Transactional
    @Query("DELETE FROM TaskItemEntity t WHERE t.taskId IN (SELECT tk.id FROM TaskEntity tk WHERE tk.productionOrderId = :poId)")
    void deleteByProductionOrderId(@Param("poId") Long poId);
}

