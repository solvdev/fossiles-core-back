package com.fossiles.fossilescorebackend.infrastructure.persistence.repository;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LeatherRequisitionEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface LeatherRequisitionRepository extends JpaRepository<LeatherRequisitionEntity, Long> {

    List<LeatherRequisitionEntity> findByCreatedAtBetweenOrderByIdDesc(LocalDateTime from, LocalDateTime to);
}
