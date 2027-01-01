package com.fossiles.fossilescorebackend.infrastructure.persistence.repository;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.TaskEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface TaskRepository extends JpaRepository<TaskEntity, Long> {
    Optional<TaskEntity> findByCode(String code);
    boolean existsByCode(String code);
    List<TaskEntity> findByProductionOrderId(Long productionOrderId);
    List<TaskEntity> findByProductionOrderIdIn(Collection<Long> productionOrderIds);

    /**
     * Líneas de OP citadas por una tarea que no está cancelada
     * ({@code task.production_order_item_id}). Una tarea sin estado también cuenta.
     */
    @Query("""
            SELECT DISTINCT t.productionOrderItemId
            FROM TaskEntity t
            WHERE t.productionOrderItemId IN :itemIds
              AND (t.status IS NULL OR t.status <> 'CANCELLED')
            """)
    List<Long> findNonCancelledItemIds(@Param("itemIds") Collection<Long> itemIds);
    List<TaskEntity> findByDesk(Integer desk);

    /**
     * Historial de mesas: tareas con mesa (la actual o la {@code worked_desk} que queda al completar)
     * cuya fecha programada, de inicio o de cierre cae en la ventana. El día exacto de cada una lo
     * decide el servicio; aquí solo se acota para no leer toda la tabla.
     */
    @Query("""
            SELECT t FROM TaskEntity t
            WHERE (t.status IS NULL OR t.status <> 'CANCELLED')
              AND (t.desk IS NOT NULL OR t.workedDesk IS NOT NULL)
              AND ((t.scheduledDate BETWEEN :from AND :to)
                   OR (t.completedAt >= :fromTs AND t.completedAt < :toExclTs)
                   OR (t.startedAt >= :fromTs AND t.startedAt < :toExclTs))
            ORDER BY t.id
            """)
    List<TaskEntity> findDeskHistoryCandidates(@Param("from") LocalDate from, @Param("to") LocalDate to,
                                               @Param("fromTs") LocalDateTime fromTs,
                                               @Param("toExclTs") LocalDateTime toExclTs);

    /** Tareas de una mesa en ciertos estados (p. ej. abiertas en la mesa de maquila). */
    long countByDeskAndStatusIn(Integer desk, Collection<String> statuses);

    @Query("SELECT t FROM TaskEntity t WHERE t.scheduledDate = :scheduledDate ORDER BY COALESCE(t.priority, 9999), t.deliveryDate, t.desk, t.id")
    List<TaskEntity> findByScheduledDate(@Param("scheduledDate") LocalDate scheduledDate);
    List<TaskEntity> findByStatus(String status);
    List<TaskEntity> findByDeskAndScheduledDate(Integer desk, LocalDate scheduledDate);

    /** Tareas sin mesa pero con fecha (cola / pendiente de asignar). */
    List<TaskEntity> findByDeskIsNullAndScheduledDate(LocalDate scheduledDate);

    /**
     * Tareas del dashboard: COALESCE(scheduled_date, completed_at::date, created_at::date) en rango.
     * Incluye sin fecha (mismo criterio que isDateInRange del controller).
     */
    @Query(value = """
            SELECT * FROM task t
            WHERE (
              COALESCE(t.scheduled_date, t.completed_at::date, t.created_at::date) IS NULL
              OR (
                COALESCE(t.scheduled_date, t.completed_at::date, t.created_at::date) >= :fromDate
                AND COALESCE(t.scheduled_date, t.completed_at::date, t.created_at::date) <= :toDate
              )
            )
            """, nativeQuery = true)
    List<TaskEntity> findForDashboardDateRange(
            @Param("fromDate") LocalDate fromDate,
            @Param("toDate") LocalDate toDate);

    /**
     * OPs que tienen alguna tarea cuyo código contiene el texto buscado.
     *
     * El auxiliar busca por el número de su boleta, que es el código de la TAREA.
     * El listado del organizador solo sabía filtrar por código de OP y cliente, así
     * que tecleando "TK-03367" no encontraba nada.
     */
    @Query("""
            SELECT DISTINCT t.productionOrderId FROM TaskEntity t
            WHERE t.productionOrderId IS NOT NULL
              AND LOWER(t.code) LIKE CONCAT('%', :search, '%')
            """)
    List<Long> findProductionOrderIdsByTaskCodeLike(@Param("search") String search);

    /**
     * "No terminadas": tareas que se empezaron un día anterior y siguen abiertas.
     *
     * A las 17:00 la gente se va y lo que quedó IN_PROGRESS se arrastra. No hace falta
     * estado nuevo ni job: la condición es esta consulta. Conservan su mesa porque nada
     * se la quita (el `desk` solo se limpia al COMPLETED y al AWAITING_WAREHOUSE).
     *
     * Se dejan fuera las AWAITING_WAREHOUSE a propósito: ésas ya terminaron en mesa y
     * lo que esperan es que bodega reciba la pieza, que es otra cola.
     */
    @Query("""
            SELECT t FROM TaskEntity t
            WHERE t.status = 'IN_PROGRESS'
              AND t.scheduledDate IS NOT NULL
              AND t.scheduledDate < :today
            ORDER BY t.scheduledDate ASC, t.desk ASC NULLS LAST, t.id
            """)
    List<TaskEntity> findUnfinishedCarryOver(@Param("today") LocalDate today);

    /** Backlog del organizador: PENDING atrasadas, sin fecha, o sin mesa (aunque la fecha sea hoy). */
    @Query("""
            SELECT t FROM TaskEntity t
            WHERE t.status = 'PENDING'
              AND (
                    t.desk IS NULL
                 OR t.scheduledDate IS NULL
                 OR t.scheduledDate < :today
              )
            ORDER BY t.scheduledDate ASC NULLS FIRST, COALESCE(t.priority, 9999), t.id
            """)
    List<TaskEntity> findPendingBacklog(@Param("today") LocalDate today);

    /**
     * "Limpiar mesas": libera mesa y fecha de TODAS las tareas PENDING (nunca toca
     * IN_PROGRESS/AWAITING_WAREHOUSE/COMPLETED/CANCELLED) para reorganizar desde cero.
     * También corrige tareas que hubieran quedado con fecha de fin de semana.
     */
    @Modifying
    @Transactional
    @Query("UPDATE TaskEntity t SET t.desk = NULL, t.scheduledDate = NULL WHERE t.status = 'PENDING'")
    int clearAllPendingDeskAssignments();

    /**
     * "Reiniciar tareas del día": libera solo la mesa (conserva la fecha) de las PENDING
     * programadas en esa fecha, para reorganizar el tablero de ese día sin tocar otros días.
     */
    @Modifying
    @Transactional
    @Query("UPDATE TaskEntity t SET t.desk = NULL WHERE t.status = 'PENDING' AND t.scheduledDate = :date")
    int clearPendingDeskAssignmentsForDate(@Param("date") LocalDate date);

    @Query("SELECT t FROM TaskEntity t WHERE t.status IN ('PENDING', 'IN_PROGRESS') ORDER BY t.scheduledDate, t.priority, t.deliveryDate")
    List<TaskEntity> findActiveTasksOrdered();

    @Query("SELECT t FROM TaskEntity t WHERE t.desk = :desk AND t.scheduledDate = :date AND t.status NOT IN ('CANCELLED')")
    List<TaskEntity> findByDeskAndDateNotCancelled(@Param("desk") Integer desk, @Param("date") LocalDate date);

    @Query("SELECT COALESCE(SUM(t.estimatedHours), 0) FROM TaskEntity t WHERE t.desk = :desk AND t.scheduledDate = :date AND t.status NOT IN ('CANCELLED')")
    Double sumEstimatedHoursByDeskAndDate(@Param("desk") Integer desk, @Param("date") LocalDate date);

    @Query("SELECT t FROM TaskEntity t WHERE t.status NOT IN ('COMPLETED', 'CANCELLED') ORDER BY t.scheduledDate, t.desk, t.priority")
    List<TaskEntity> findPendingAndInProgressOrdered();

    /**
     * Tareas completadas desde {@code since} sin materiales entregados: producción las cerró antes de que
     * bodega las despachara. La vista de materiales las sigue mostrando para poder registrar la entrega.
     */
    @Query("""
            SELECT t FROM TaskEntity t
            WHERE t.status = 'COMPLETED'
              AND t.completedAt >= :since
              AND (t.materialsDelivered IS NULL OR t.materialsDelivered = FALSE)
            ORDER BY t.completedAt DESC
            """)
    List<TaskEntity> findCompletedWithoutMaterialsSince(@Param("since") LocalDateTime since);

    @Query("""
            SELECT t FROM TaskEntity t
            WHERE t.status = 'COMPLETED'
              AND t.estimatedHours IS NOT NULL AND t.estimatedHours > 0
              AND t.actualDurationMinutes IS NOT NULL AND t.actualDurationMinutes > 0
              AND t.completedAt IS NOT NULL
              AND t.completedAt >= :fromDateTime
            """)
    List<TaskEntity> findCompletedWithTimingSince(@Param("fromDateTime") LocalDateTime fromDateTime);

    /**
     * Tareas pendientes con al menos un producto SIN troquelar.
     *
     * <p>Es la fuente de la lista por troquelar del Organizador: lo que falta cortar antes de
     * que pueda bajar a mesa.
     *
     * <p>Van primero las de ventas en linea (OPL) y luego las de cliente kiosko (OPCK).
     *
     * <p>Excluye cinchos porque el Organizador tambien los excluye -se gestionan en su propia
     * vista-, y son la inmensa mayoria de las tareas pendientes del sistema: sin este filtro
     * la lista saldria ahogada en trabajo que no le corresponde.
     */
    @Query("""
            SELECT t FROM TaskEntity t
            WHERE t.status = 'PENDING'
              AND EXISTS (
                SELECT 1 FROM TaskItemEntity ti
                WHERE ti.taskId = t.id
                  AND (ti.dieCutReady IS NULL OR ti.dieCutReady = FALSE)
              )
              AND NOT EXISTS (
                SELECT 1 FROM ProductionOrderEntity po
                WHERE po.id = t.productionOrderId
                  AND UPPER(TRIM(COALESCE(po.orderType, ''))) IN ('CINCHOS', 'CINCHOS_FOSSILES', 'CINCHOS_MARCAS')
              )
            ORDER BY CASE WHEN UPPER(COALESCE(t.productionOrderCode, '')) LIKE 'OPL%' THEN 0
                          WHEN UPPER(COALESCE(t.productionOrderCode, '')) LIKE 'OPCK%' THEN 1
                          ELSE 2 END,
                     t.deliveryDate ASC NULLS LAST, t.id ASC
            """)
    List<TaskEntity> findPendingWithUncutItems();

    /**
     * Cola de «Cuero por entregar» de Materiales: tareas pendientes con algún producto sin cuero.
     * Igual que la lista por troquelar, sin cinchos (van por su propia vía, incluida su tarea de materiales).
     * Primero las ventas en línea (OPL) y las de cliente kiosko (OPCK).
     */
    @Query("""
            SELECT t FROM TaskEntity t
            WHERE t.status = 'PENDING'
              AND (t.leatherDelivered IS NULL OR t.leatherDelivered = FALSE)
              AND EXISTS (
                SELECT 1 FROM TaskItemEntity ti
                WHERE ti.taskId = t.id
                  AND (ti.leatherDelivered IS NULL OR ti.leatherDelivered = FALSE)
              )
              AND NOT EXISTS (
                SELECT 1 FROM ProductionOrderEntity po
                WHERE po.id = t.productionOrderId
                  AND (UPPER(TRIM(COALESCE(po.orderType, ''))) IN ('CINCHOS', 'CINCHOS_FOSSILES', 'CINCHOS_MARCAS')
                       OR po.status IN ('COMPLETED', 'CANCELLED'))
              )
            ORDER BY CASE WHEN UPPER(COALESCE(t.productionOrderCode, '')) LIKE 'OPL%' THEN 0
                          WHEN UPPER(COALESCE(t.productionOrderCode, '')) LIKE 'OPCK%' THEN 1
                          ELSE 2 END,
                     t.scheduledDate ASC NULLS LAST, t.deliveryDate ASC NULLS LAST, t.id ASC
            """)
    List<TaskEntity> findPendingWithoutLeather();

    /**
     * Tareas del tablero de un día: las activas (ni CANCELLED ni COMPLETED) programadas ese día,
     * más las pendientes o en proceso sin mesa cuya fecha es nula o anterior. Las
     * AWAITING_WAREHOUSE (sin mesa por diseño) solo entran si son de ese día: de otro modo todas
     * las que esperan bodega inundarían el tablero. Sin tareas de OPs de cinchos.
     *
     * <p>Con {@code carryFrom} (el día hábil anterior) entran también las IN_PROGRESS con mesa de
     * ese día (las que quedaron a medias a las 17:00): se retoman en la misma mesa, que es la de
     * su boleta. Solo las de ese día, no de más atrás: las viejas confunden y ya están en «No
     * terminadas». {@code null} = sin arrastre (un día pasado, sábado o domingo).
     */
    @Query("""
            SELECT t FROM TaskEntity t
            WHERE t.status NOT IN ('CANCELLED', 'COMPLETED')
              AND (
                    t.scheduledDate = :date
                 OR (t.status IN ('PENDING', 'IN_PROGRESS')
                     AND t.desk IS NULL
                     AND (t.scheduledDate IS NULL OR t.scheduledDate < :date))
                 OR (t.status = 'IN_PROGRESS'
                     AND t.desk IS NOT NULL
                     AND t.scheduledDate = :carryFrom)
              )
              AND NOT EXISTS (
                SELECT 1 FROM ProductionOrderEntity po
                WHERE po.id = t.productionOrderId
                  AND UPPER(TRIM(COALESCE(po.orderType, ''))) IN ('CINCHOS', 'CINCHOS_FOSSILES', 'CINCHOS_MARCAS')
              )
            ORDER BY t.desk ASC NULLS LAST, COALESCE(t.priority, 9999), t.id
            """)
    List<TaskEntity> findBoardTasks(@Param("date") LocalDate date, @Param("carryFrom") LocalDate carryFrom);

    /** Cuántas tareas trae {@link #findPendingWithUncutItems()} (pestaña «Por cortar»). */
    @Query("""
            SELECT COUNT(t) FROM TaskEntity t
            WHERE t.status = 'PENDING'
              AND EXISTS (
                SELECT 1 FROM TaskItemEntity ti
                WHERE ti.taskId = t.id
                  AND (ti.dieCutReady IS NULL OR ti.dieCutReady = FALSE)
              )
              AND NOT EXISTS (
                SELECT 1 FROM ProductionOrderEntity po
                WHERE po.id = t.productionOrderId
                  AND UPPER(TRIM(COALESCE(po.orderType, ''))) IN ('CINCHOS', 'CINCHOS_FOSSILES', 'CINCHOS_MARCAS')
              )
            """)
    long countPendingWithUncutItems();

    /** Cuántas tareas trae {@link #findPendingBacklog}, sin las de OPs de cinchos. */
    @Query("""
            SELECT COUNT(t) FROM TaskEntity t
            WHERE t.status = 'PENDING'
              AND (t.desk IS NULL OR t.scheduledDate IS NULL OR t.scheduledDate < :today)
              AND NOT EXISTS (
                SELECT 1 FROM ProductionOrderEntity po
                WHERE po.id = t.productionOrderId
                  AND UPPER(TRIM(COALESCE(po.orderType, ''))) IN ('CINCHOS', 'CINCHOS_FOSSILES', 'CINCHOS_MARCAS')
              )
            """)
    long countPendingBacklog(@Param("today") LocalDate today);

    /** Cuántas tareas trae {@link #findUnfinishedCarryOver}, sin las de OPs de cinchos. */
    @Query("""
            SELECT COUNT(t) FROM TaskEntity t
            WHERE t.status = 'IN_PROGRESS'
              AND t.scheduledDate IS NOT NULL
              AND t.scheduledDate < :today
              AND NOT EXISTS (
                SELECT 1 FROM ProductionOrderEntity po
                WHERE po.id = t.productionOrderId
                  AND UPPER(TRIM(COALESCE(po.orderType, ''))) IN ('CINCHOS', 'CINCHOS_FOSSILES', 'CINCHOS_MARCAS')
              )
            """)
    long countUnfinishedCarryOver(@Param("today") LocalDate today);

    @Query("SELECT DISTINCT t.scheduledDate FROM TaskEntity t WHERE t.status NOT IN ('COMPLETED', 'CANCELLED') ORDER BY t.scheduledDate")
    List<LocalDate> findDistinctScheduledDates();

    @Modifying
    @Transactional
    @Query("DELETE FROM TaskEntity t WHERE t.productionOrderId = :productionOrderId")
    void deleteByProductionOrderId(@Param("productionOrderId") Long productionOrderId);

    /**
     * Cuando se reduce la cantidad de mesas activas desde una fecha efectiva, se limpian las tareas
     * que quedaron en mesas fuera de rango para que vuelvan a \"Sin asignar\" (desk = null).
     * Las mesas especiales (maquila) en {@code keepDesks} no se tocan: su número está fuera
     * del rango de planta a propósito. La lista no puede ir vacía (usar {@code -1}).
     *
     * @return cantidad de tareas actualizadas
     */
    @Modifying
    @Transactional
    @Query("""
            UPDATE TaskEntity t
            SET t.desk = NULL
            WHERE t.scheduledDate >= :effectiveDate
            AND t.desk IS NOT NULL
            AND t.desk > :maxDesk
            AND t.desk NOT IN :keepDesks
            AND t.status IN ('PENDING', 'IN_PROGRESS')
            """)
    int clearDeskOutOfRangeFromDate(@Param("effectiveDate") LocalDate effectiveDate, @Param("maxDesk") int maxDesk,
                                    @Param("keepDesks") Collection<Integer> keepDesks);

    @Query("""
            SELECT DISTINCT t FROM TaskEntity t
            WHERE t.status <> 'CANCELLED'
            AND (
              (t.materialsDeliveredAt IS NOT NULL AND t.materialsDeliveredAt >= :start AND t.materialsDeliveredAt < :end)
              OR EXISTS (
                SELECT 1 FROM TaskItemEntity ti
                WHERE ti.taskId = t.id
                AND ti.materialsDeliveredAt IS NOT NULL
                AND ti.materialsDeliveredAt >= :start
                AND ti.materialsDeliveredAt < :end
              )
            )
            ORDER BY t.id DESC
            """)
    List<TaskEntity> findTasksWithMaterialsDeliveredBetween(@Param("start") LocalDateTime start, @Param("end") LocalDateTime end);
}
