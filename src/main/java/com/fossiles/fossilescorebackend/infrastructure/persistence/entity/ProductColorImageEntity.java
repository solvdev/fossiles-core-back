package com.fossiles.fossilescorebackend.infrastructure.persistence.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/** Imagen de un producto para la tienda en línea. Sin color = imagen general del producto. */
@Entity
@Table(name = "product_color_image")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProductColorImageEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "product_id", nullable = false)
    private Long productId;

    /** Null = imagen general. */
    @Column(name = "color_id")
    private Long colorId;

    @Column(nullable = false, length = 500)
    private String url;

    @Column(name = "thumb_url", length = 500)
    private String thumbUrl;

    @Column(name = "sort_order", nullable = false)
    @Builder.Default
    private Integer sortOrder = 0;

    /** Referencia de la imagen en la tienda anterior; evita subirla dos veces. */
    @Column(name = "legacy_ref", length = 120)
    private String legacyRef;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "created_by")
    private Long createdBy;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        if (sortOrder == null) sortOrder = 0;
    }
}
