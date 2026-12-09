package com.fossiles.fossilescorebackend.infrastructure.persistence.repository;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductColorImageEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface ProductColorImageRepository extends JpaRepository<ProductColorImageEntity, Long> {
    List<ProductColorImageEntity> findByProductIdOrderBySortOrderAscIdAsc(Long productId);
    List<ProductColorImageEntity> findByProductIdInOrderBySortOrderAscIdAsc(Collection<Long> productIds);
    Optional<ProductColorImageEntity> findFirstByProductIdAndLegacyRef(Long productId, String legacyRef);
}
