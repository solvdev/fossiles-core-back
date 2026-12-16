package com.fossiles.fossilescorebackend.infrastructure.persistence.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/** Foto de una categoría (section vacía) o de una sección de la tienda en línea. */
@Entity
@Table(name = "store_section_image")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StoreSectionImageEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(length = 20, nullable = false)
    private String department;

    /** Vacío = la foto de la categoría completa. */
    @Column(length = 40, nullable = false)
    @Builder.Default
    private String section = "";

    @Column(name = "image_url", length = 500, nullable = false)
    private String imageUrl;

    @Column(name = "updated_at")
    private LocalDateTime updatedAt;

    @Column(name = "updated_by")
    private Long updatedBy;

    @PrePersist
    @PreUpdate
    protected void onSave() {
        updatedAt = LocalDateTime.now();
        if (section == null) section = "";
    }
}
