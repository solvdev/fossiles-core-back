package com.fossiles.fossilescorebackend.infrastructure.persistence.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/** Ficha del producto para la tienda en línea: si se publica, con qué nombre y en qué sección aparece. */
@Entity
@Table(name = "product_web")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProductWebEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "product_id", nullable = false, unique = true)
    private Long productId;

    @Column(nullable = false)
    @Builder.Default
    private Boolean published = false;

    /** Nombre en la tienda. Vacío = el nombre del producto. */
    @Column(name = "web_name", length = 150)
    private String webName;

    /** DAMAS, CABALLEROS o NINOS. */
    @Column(length = 20)
    private String department;

    /** Slug de la sección: billeteras, bolsos, cinchos... */
    @Column(length = 40)
    private String section;

    @Column(name = "web_group", length = 80)
    private String webGroup;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Column(name = "sort_order", nullable = false)
    @Builder.Default
    private Integer sortOrder = 0;

    /** Sale primero en los destacados del inicio y de su departamento. */
    @Column(nullable = false)
    @Builder.Default
    private Boolean featured = false;

    /** Colores que no se muestran en la web, uno por línea. */
    @Column(name = "hidden_colors", columnDefinition = "TEXT")
    private String hiddenColors;

    /** Código del producto en la tienda anterior. */
    /** Video del producto ya normalizado (enlace de inserción de YouTube o Vimeo). */
    @Column(name = "video_url", length = 300)
    private String videoUrl;

    /** Medidas, una por línea (la «descL2» de la página vieja). */
    @Column(columnDefinition = "TEXT")
    private String measures;

    /** Descuento solo para la web, en %. Null o 0 = sin descuento web. */
    @Column(name = "discount_percent", precision = 5, scale = 2)
    private java.math.BigDecimal discountPercent;

    @Column(name = "legacy_code", length = 30)
    private String legacyCode;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "created_by")
    private Long createdBy;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @Column(name = "updated_by")
    private Long updatedBy;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
        updatedAt = LocalDateTime.now();
        if (published == null) published = false;
        if (sortOrder == null) sortOrder = 0;
        if (featured == null) featured = false;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
