package com.fossiles.fossilescorebackend.infrastructure.persistence.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Entity
@Table(name = "supplier")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SupplierEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Código del proveedor: PV001, PV002… Único. */
    @Column(name = "code", length = 10, unique = true)
    private String code;

    @Column(length = 150)
    private String name;

    @Column(unique = true, length = 30)
    private String nit;

    @Column(length = 30)
    private String phone;

    @Column(length = 120)
    private String email;

    @Column(length = 200)
    private String address;

    @Column(length = 20)
    private String status;

    /** Nombre que sale en el cheque, si es distinto del nombre comercial. */
    @Column(name = "payee_name", length = 200)
    private String payeeName;

    @Column(name = "credit_days", nullable = false)
    @lombok.Builder.Default
    private Integer creditDays = 30;

    /** Verdadero: proveedor a crédito (lo normal en cuentas por pagar). Falso: se le paga de contado. */
    @Column(name = "is_credit", nullable = false)
    @lombok.Builder.Default
    private Boolean credit = true;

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
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = LocalDateTime.now();
    }
}

