package com.fossiles.fossilescorebackend.infrastructure.persistence.entity;

import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Entity
@Table(name = "online_sale_return")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OnlineSaleReturnEntity {

    /** Registrado, pero el producto sigue con el cliente: no ha entrado a inventario. */
    public static final String RECEPTION_PENDING = "PENDIENTE";
    /** El producto ya está en bodega y entró a inventario. */
    public static final String RECEPTION_RECEIVED = "RECIBIDO";
    /** Cerrado sin que llegara todo: lo que falta se lo quedó el cliente. */
    public static final String RECEPTION_NOT_RECEIVED = "NO_RECIBIDO";
    /** Condición mientras nadie ha visto el producto. */
    public static final String CONDITION_UNCHECKED = "SIN REVISAR";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "online_sale_id", nullable = false)
    private Long onlineSaleId;

    @Column(name = "related_shipment_number", length = 50)
    private String relatedShipmentNumber;

    /** ENVL del envío de cambio (nuevo o existente) al que quedó asignado este cambio. */
    @Column(name = "exchange_shipment_number", length = 50)
    private String exchangeShipmentNumber;

    @Column(name = "return_reason", length = 500)
    private String returnReason;

    /** BUENO, DAÑADO, USADO; SIN REVISAR mientras el producto no ha llegado */
    @Column(name = "item_condition", length = 30)
    private String itemCondition;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @Column(name = "created_by")
    private Long createdBy;

    /** PENDIENTE, RECIBIDO o NO_RECIBIDO. Solo lo recibido mueve inventario. */
    @Column(name = "reception_status", nullable = false, length = 20)
    private String receptionStatus;

    @Column(name = "received_at")
    private LocalDateTime receivedAt;

    @Column(name = "received_by")
    private Long receivedBy;

    @Column(name = "reception_notes", length = 500)
    private String receptionNotes;

    @PrePersist
    protected void onCreate() {
        createdAt = GuatemalaDateTime.now();
        if (itemCondition == null || itemCondition.isBlank()) itemCondition = "BUENO";
        if (receptionStatus == null || receptionStatus.isBlank()) receptionStatus = RECEPTION_RECEIVED;
    }
}

