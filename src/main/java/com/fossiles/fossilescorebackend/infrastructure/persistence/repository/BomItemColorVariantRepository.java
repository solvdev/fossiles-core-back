package com.fossiles.fossilescorebackend.infrastructure.persistence.repository;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.BomItemColorVariantEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface BomItemColorVariantRepository extends JpaRepository<BomItemColorVariantEntity, Long> {
    List<BomItemColorVariantEntity> findByBomItemIdIn(Collection<Long> bomItemIds);

    List<BomItemColorVariantEntity> findByBomItemIdInAndColorId(Collection<Long> bomItemIds, Long colorId);

    void deleteByBomItemIdIn(Collection<Long> bomItemIds);
}
