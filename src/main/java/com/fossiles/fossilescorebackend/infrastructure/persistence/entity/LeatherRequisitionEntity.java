package com.fossiles.fossilescorebackend.infrastructure.persistence.entity;

import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * Vale de requisición de cuero: una entrega de Materiales a producción, de una o varias tareas.
 * Las salidas del kardex que la componen llevan su {@code requisition_id}.
 */
@Entity
@Table(name = "leather_requisition")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LeatherRequisitionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Folio REQC-00001; se arma con el id después de guardar. */
    @Column(name = "code", length = 30, unique = true)
    private String code;

    @Column(name = "received_by", nullable = false, length = 150)
    private String receivedBy;

    @Column(name = "delivered_by", length = 150)
    private String deliveredBy;

    @Column(name = "observations", length = 500)
    private String observations;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "created_by")
    private Long createdBy;

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) createdAt = GuatemalaDateTime.now();
    }
}
