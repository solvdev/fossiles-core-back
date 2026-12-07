package com.fossiles.fossilescorebackend.infrastructure.persistence.repository;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LeatherMovementEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface LeatherMovementRepository extends JpaRepository<LeatherMovementEntity, Long> {

    /** Serializa la anulación de un movimiento contra la reversa desde el producto. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM LeatherMovementEntity m WHERE m.id = :id")
    Optional<LeatherMovementEntity> findByIdForUpdate(@Param("id") Long id);

    /** Salida activa de un producto de tarea (a lo sumo una, por índice único). */
    Optional<LeatherMovementEntity> findFirstByTaskItemIdAndMovementType(Long taskItemId, String movementType);

    /** Todas las salidas de un producto de tarea: un color combinado X/Y sin receta propia tiene una por cuero. */
    List<LeatherMovementEntity> findByTaskItemIdAndMovementType(Long taskItemId, String movementType);

    List<LeatherMovementEntity> findByTaskItemIdInAndMovementType(Collection<Long> taskItemIds, String movementType);

    /** Entregas por OP desde el kardex (sin producto) de varias órdenes. */
    List<LeatherMovementEntity> findByProductionOrderIdInAndMovementTypeAndTaskItemIdIsNull(
            Collection<Long> productionOrderIds, String movementType);

    List<LeatherMovementEntity> findByRequisitionIdInOrderByIdAsc(Collection<Long> requisitionIds);

    boolean existsByTaskItemIdInAndMovementType(Collection<Long> taskItemIds, String movementType);

    List<LeatherMovementEntity> findByMaterialIdOrderByCreatedAtDesc(Long materialId);

    List<LeatherMovementEntity> findByMovementDateBetweenOrderByCreatedAtDesc(LocalDate from, LocalDate to);

    List<LeatherMovementEntity> findByMaterialIdAndMovementDateBetweenOrderByMovementDateAscCreatedAtAsc(
            Long materialId, LocalDate from, LocalDate to);

    List<LeatherMovementEntity> findByProductionOrderIdOrderByCreatedAtDesc(Long productionOrderId);

    List<LeatherMovementEntity> findAllByOrderByCreatedAtDesc();

    /** Hay un movimiento registrado después de este (id mayor) para el mismo cuero. */
    boolean existsByMaterialIdAndIdGreaterThan(Long materialId, Long id);

    @Query("""
            SELECT m.materialId, MAX(m.movementDate)
            FROM LeatherMovementEntity m
            WHERE m.movementType = 'ENTRADA' AND m.materialId IN :ids
            GROUP BY m.materialId
            """)
    List<Object[]> findLastEntradaDateByMaterialIds(@Param("ids") Collection<Long> ids);
}

