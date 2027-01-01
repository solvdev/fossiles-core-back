package com.fossiles.fossilescorebackend.infrastructure.persistence.repository;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.OnlineSaleReturnEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface OnlineSaleReturnRepository extends JpaRepository<OnlineSaleReturnEntity, Long> {
    List<OnlineSaleReturnEntity> findByCreatedAtBetweenOrderByIdDesc(LocalDateTime start, LocalDateTime end);
    List<OnlineSaleReturnEntity> findAllByOrderByIdDesc();
    List<OnlineSaleReturnEntity> findByReceptionStatusOrderByIdAsc(String receptionStatus);
    boolean existsByOnlineSaleIdAndReceptionStatus(Long onlineSaleId, String receptionStatus);

    /** Dos personas recibiendo el mismo cambio a la vez no deben ingresarlo dos veces. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM OnlineSaleReturnEntity r WHERE r.id = :id")
    Optional<OnlineSaleReturnEntity> findByIdForUpdate(@Param("id") Long id);
    List<OnlineSaleReturnEntity> findByOnlineSaleIdInOrderByIdAsc(java.util.Collection<Long> onlineSaleIds);
}

