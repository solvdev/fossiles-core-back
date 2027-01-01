package com.fossiles.fossilescorebackend.infrastructure.persistence.repository;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LeatherCostHistoryEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface LeatherCostHistoryRepository extends JpaRepository<LeatherCostHistoryEntity, Long> {

    Optional<LeatherCostHistoryEntity> findByMovementId(Long movementId);
}
