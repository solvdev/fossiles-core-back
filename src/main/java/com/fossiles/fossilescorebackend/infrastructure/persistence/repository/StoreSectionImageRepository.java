package com.fossiles.fossilescorebackend.infrastructure.persistence.repository;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.StoreSectionImageEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface StoreSectionImageRepository extends JpaRepository<StoreSectionImageEntity, Long> {
    List<StoreSectionImageEntity> findAllByOrderByDepartmentAscSectionAsc();

    Optional<StoreSectionImageEntity> findByDepartmentAndSection(String department, String section);
}
