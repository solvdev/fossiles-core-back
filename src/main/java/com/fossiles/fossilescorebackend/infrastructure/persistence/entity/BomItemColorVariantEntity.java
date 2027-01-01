package com.fossiles.fossilescorebackend.infrastructure.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Para un color del producto, la línea de la receta usa otro material (p. ej. la plaquita en oro en vez de
 * níquel). {@code quantity} null = la misma cantidad de la línea base.
 */
@Entity
@Table(name = "bom_item_color_variant")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BomItemColorVariantEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "bom_item_id", nullable = false)
    private Long bomItemId;

    @Column(name = "color_id", nullable = false)
    private Long colorId;

    @Column(name = "material_id", nullable = false)
    private Long materialId;

    @Column(name = "quantity", precision = 10, scale = 3)
    private BigDecimal quantity;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
