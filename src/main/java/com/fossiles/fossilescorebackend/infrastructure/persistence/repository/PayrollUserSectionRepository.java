package com.fossiles.fossilescorebackend.infrastructure.persistence.repository;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.PayrollUserSectionEntity;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.Set;

public interface PayrollUserSectionRepository extends Repository<PayrollUserSectionEntity, Long> {
    @Query("SELECT s.payGroup FROM PayrollUserSectionEntity s WHERE s.userId = :userId")
    Set<String> findGroups(@Param("userId") Long userId);
}
