package com.fossiles.fossilescorebackend.infrastructure.persistence.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/** Pedido de la tienda en línea ya convertido en venta: un pedido solo puede crear una venta. */
@Entity
@Table(name = "store_order")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StoreOrderEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "store_order_id", nullable = false, unique = true, length = 64)
    private String storeOrderId;

    @Column(name = "online_sale_id", nullable = false)
    private Long onlineSaleId;

    @Column(name = "created_at")
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }
}
