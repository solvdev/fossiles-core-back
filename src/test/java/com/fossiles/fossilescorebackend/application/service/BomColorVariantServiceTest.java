package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.BomEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.BomItemColorVariantEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.BomItemEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.BomItemColorVariantRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Una receta, con el herraje que cambia según el color del producto. */
@ExtendWith(MockitoExtension.class)
class BomColorVariantServiceTest {

    @Mock private BomItemColorVariantRepository repository;

    private static final long CAFE = 2L;
    private static final long NEGRO = 3L;

    private BomEntity bom() {
        return BomEntity.builder().id(1L).items(List.of(
                BomItemEntity.builder().id(10L).bomId(1L).materialId(100L).quantity(new BigDecimal("1")).build(),
                BomItemEntity.builder().id(11L).bomId(1L).materialId(200L).quantity(new BigDecimal("4")).build()))
                .build();
    }

    @Test
    void colorWithVariantGetsItsHardwareAndKeepsTheRest() {
        BomColorVariantService service = new BomColorVariantService(repository);
        when(repository.findByBomItemIdInAndColorId(anyCollection(), eq(CAFE))).thenReturn(List.of(
                BomItemColorVariantEntity.builder().bomItemId(10L).colorId(CAFE).materialId(101L).build()));

        List<BomItemEntity> items = service.itemsForColor(bom(), CAFE);

        assertThat(items).extracting(BomItemEntity::getMaterialId).containsExactly(101L, 200L);
        assertThat(items.get(0).getQuantity()).isEqualByComparingTo("1");
    }

    @Test
    void variantCanChangeTheQuantity() {
        BomColorVariantService service = new BomColorVariantService(repository);
        when(repository.findByBomItemIdInAndColorId(anyCollection(), eq(CAFE))).thenReturn(List.of(
                BomItemColorVariantEntity.builder().bomItemId(11L).colorId(CAFE).materialId(201L)
                        .quantity(new BigDecimal("2")).build()));

        List<BomItemEntity> items = service.itemsForColor(bom(), CAFE);

        assertThat(items.get(1).getMaterialId()).isEqualTo(201L);
        assertThat(items.get(1).getQuantity()).isEqualByComparingTo("2");
    }

    @Test
    void colorWithoutVariantUsesTheBaseRecipe() {
        BomColorVariantService service = new BomColorVariantService(repository);
        when(repository.findByBomItemIdInAndColorId(anyCollection(), eq(NEGRO))).thenReturn(List.of());

        assertThat(service.itemsForColor(bom(), NEGRO)).extracting(BomItemEntity::getMaterialId)
                .containsExactly(100L, 200L);
    }

    @Test
    void lineWithoutColorUsesTheBaseRecipe() {
        BomColorVariantService service = new BomColorVariantService(repository);

        assertThat(service.itemsForColor(bom(), null)).extracting(BomItemEntity::getMaterialId)
                .containsExactly(100L, 200L);
        verifyNoInteractions(repository);
    }
}
