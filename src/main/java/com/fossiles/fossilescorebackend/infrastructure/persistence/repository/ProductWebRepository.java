package com.fossiles.fossilescorebackend.infrastructure.persistence.repository;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductWebEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface ProductWebRepository extends JpaRepository<ProductWebEntity, Long> {
    Optional<ProductWebEntity> findByProductId(Long productId);
    List<ProductWebEntity> findByPublishedTrue();
    List<ProductWebEntity> findByProductIdInAndPublishedTrue(Collection<Long> productIds);
}
