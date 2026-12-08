package com.fossiles.fossilescorebackend.infrastructure.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Check;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Cada cambio del promedio móvil de un cuero. {@code movement_id} es único: una recepción se corrige
 * actualizando su fila, no insertando otra. La tabla en producción la crea
 * {@code docs/sql/leather_moving_avg.sql}; Hibernate no debe alterarla en prod ({@code ddl-auto=validate}).
 */
@Entity
@Table(name = "leather_cost_history", indexes = {
        @Index(name = "idx_leather_cost_history_material_created", columnList = "material_id, created_at")
})
@Check(constraints = "source IN ('SEED', 'RECEPTION', 'DELIVERY_CANCEL')")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LeatherCostHistoryEntity {

    public static final String SOURCE_SEED = "SEED";
    public static final String SOURCE_RECEPTION = "RECEPTION";
    public static final String SOURCE_DELIVERY_CANCEL = "DELIVERY_CANCEL";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "material_id", nullable = false)
    private Long materialId;

    /** Null en la semilla. Único: PostgreSQL admite varios NULL. */
    @Column(name = "movement_id", unique = true)
    private Long movementId;

    @Column(name = "qty_before", precision = 14, scale = 3)
    private BigDecimal qtyBefore;

    @Column(name = "avg_before", precision = 14, scale = 6)
    private BigDecimal avgBefore;

    @Column(name = "qty_in", precision = 14, scale = 3)
    private BigDecimal qtyIn;

    @Column(name = "landed_unit_cost", precision = 14, scale = 6)
    private BigDecimal landedUnitCost;

    @Column(name = "qty_after", precision = 14, scale = 3)
    private BigDecimal qtyAfter;

    @Column(name = "avg_after", precision = 14, scale = 6)
    private BigDecimal avgAfter;

    @Column(name = "source", nullable = false, length = 20)
    private String source;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;
}
