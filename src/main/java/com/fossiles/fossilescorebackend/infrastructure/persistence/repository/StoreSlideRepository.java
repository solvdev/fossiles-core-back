package com.fossiles.fossilescorebackend.infrastructure.persistence.repository;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.StoreSlideEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface StoreSlideRepository extends JpaRepository<StoreSlideEntity, Long> {
    List<StoreSlideEntity> findAllByOrderBySortOrderAscIdAsc();
}
