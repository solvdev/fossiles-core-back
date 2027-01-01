package com.fossiles.fossilescorebackend.infrastructure.persistence.repository;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.StoreOrderEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface StoreOrderRepository extends JpaRepository<StoreOrderEntity, Long> {
    Optional<StoreOrderEntity> findByStoreOrderId(String storeOrderId);
}
