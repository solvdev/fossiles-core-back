package com.fossiles.fossilescorebackend.infrastructure.persistence.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;

@Entity
@Table(name = "online_sale_item")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OnlineSaleItemEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "online_sale_id", nullable = false)
    private Long onlineSaleId;

    @Column(name = "product_id")
    private Long productId;

    @Column(name = "product_code", length = 30)
    private String productCode;

    @Column(name = "product_name", length = 150)
    private String productName;

    @Column(name = "color_id")
    private Long colorId;

    @Column(name = "color_name", length = 100)
    private String colorName;

    @Column(name = "size", length = 50)
    private String size;

    @Column(name = "quantity")
    private Integer quantity;

    @Column(name = "unit_price", precision = 12, scale = 2)
    private BigDecimal unitPrice;

    /** quantity * unitPrice */
    @Column(name = "subtotal", precision = 12, scale = 2)
    private BigDecimal subtotal;

    /**
     * Ruta después de resolver venta mixta: DISPATCH (stock PT/Devoluciones) o PRODUCE (OP).
     * NULL = venta sin clasificar por línea (datos legacy o sólo despacho directo histórico).
     */
    @Column(name = "fulfillment_route", length = 20)
    private String fulfillmentRoute;

    /**
     * Bodega de la que el usuario dijo que sale la línea tomada de inventario: DEVOLUCIONES o BODEGA_PT.
     * NULL = no se eligió y aplica la regla de venta en línea (Devoluciones primero). No aplica a piezas producidas.
     */
    @Column(name = "dispatch_warehouse", length = 20)
    private String dispatchWarehouse;

    public static final String WAREHOUSE_PT = "BODEGA_PT";
    public static final String WAREHOUSE_RETURNS = "DEVOLUCIONES";

    @PrePersist
    @PreUpdate
    protected void calculateSubtotal() {
        if (unitPrice != null && quantity != null) {
            this.subtotal = unitPrice.multiply(BigDecimal.valueOf(quantity));
        }
    }
}

