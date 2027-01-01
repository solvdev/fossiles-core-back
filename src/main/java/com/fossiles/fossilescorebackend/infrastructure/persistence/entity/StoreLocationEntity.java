package com.fossiles.fossilescorebackend.infrastructure.persistence.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/** Tienda física que aparece en la página /tiendas. */
@Entity
@Table(name = "store_location")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StoreLocationEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(length = 120, nullable = false)
    private String name;

    @Column(length = 300)
    private String address;

    @Column(length = 60)
    private String department;

    @Column(length = 40)
    private String phone;

    @Column(name = "map_url", length = 600)
    private String mapUrl;

    @Column(name = "photo_url", length = 500)
    private String photoUrl;

    @Column(name = "logo_url", length = 500)
    private String logoUrl;

    /** Una línea por día. */
    @Column(columnDefinition = "TEXT")
    private String hours;

    @Column(name = "sort_order", nullable = false)
    @Builder.Default
    private Integer sortOrder = 0;

    @Column(nullable = false)
    @Builder.Default
    private Boolean active = true;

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
        updatedAt = createdAt;
        if (sortOrder == null) sortOrder = 0;
        if (active == null) active = true;
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}
