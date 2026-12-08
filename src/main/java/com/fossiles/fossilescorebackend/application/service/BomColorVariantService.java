package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.BomEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.BomItemColorVariantEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.BomItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.BomItemColorVariantRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Una sola receta por producto, con herrajes que cambian según el color: la línea de la receta puede decir
 * «para NEGRO usar la plaquita de níquel, para CAFE la de oro». Aquí se obtienen las líneas ya ajustadas al
 * color que se produce; el resto de la receta queda igual.
 */
@Service
@RequiredArgsConstructor
public class BomColorVariantService {

    private final BomItemColorVariantRepository variantRepository;

    /** Líneas de la receta para ese color (copias sin guardar si alguna cambia). */
    public List<BomItemEntity> itemsForColor(BomEntity bom, Long colorId) {
        if (bom == null || bom.getItems() == null) {
            return List.of();
        }
        return itemsForColor(bom.getItems(), colorId);
    }

    public List<BomItemEntity> itemsForColor(List<BomItemEntity> items, Long colorId) {
        if (items == null || items.isEmpty() || colorId == null) {
            return items == null ? List.of() : items;
        }
        List<Long> ids = items.stream().map(BomItemEntity::getId).filter(Objects::nonNull).toList();
        if (ids.isEmpty()) {
            return items;
        }
        Map<Long, BomItemColorVariantEntity> byItem = new HashMap<>();
        for (BomItemColorVariantEntity v : variantRepository.findByBomItemIdInAndColorId(ids, colorId)) {
            byItem.putIfAbsent(v.getBomItemId(), v);
        }
        if (byItem.isEmpty()) {
            return items;
        }
        List<BomItemEntity> out = new ArrayList<>(items.size());
        for (BomItemEntity item : items) {
            out.add(apply(item, byItem.get(item.getId())));
        }
        return out;
    }

    /** Variantes de varias líneas: línea → color → variante. */
    public Map<Long, Map<Long, BomItemColorVariantEntity>> load(Collection<Long> bomItemIds) {
        Map<Long, Map<Long, BomItemColorVariantEntity>> out = new HashMap<>();
        if (bomItemIds == null || bomItemIds.isEmpty()) {
            return out;
        }
        List<Long> ids = bomItemIds.stream().filter(Objects::nonNull).distinct().toList();
        for (int i = 0; i < ids.size(); i += 500) {
            for (BomItemColorVariantEntity v : variantRepository.findByBomItemIdIn(ids.subList(i, Math.min(i + 500, ids.size())))) {
                out.computeIfAbsent(v.getBomItemId(), k -> new HashMap<>()).putIfAbsent(v.getColorId(), v);
            }
        }
        return out;
    }

    /** La línea con el material (y la cantidad, si la variante la fija) del color; sin variante, la misma línea. */
    public static BomItemEntity apply(BomItemEntity item, BomItemColorVariantEntity variant) {
        if (item == null || variant == null || variant.getMaterialId() == null) {
            return item;
        }
        return BomItemEntity.builder()
                .id(item.getId())
                .bomId(item.getBomId())
                .materialId(variant.getMaterialId())
                .quantity(variant.getQuantity() != null ? variant.getQuantity() : item.getQuantity())
                .measurement(item.getMeasurement())
                .measurementUnit(item.getMeasurementUnit())
                .createdAt(item.getCreatedAt())
                .createdBy(item.getCreatedBy())
                .updatedAt(item.getUpdatedAt())
                .updatedBy(item.getUpdatedBy())
                .build();
    }
}
