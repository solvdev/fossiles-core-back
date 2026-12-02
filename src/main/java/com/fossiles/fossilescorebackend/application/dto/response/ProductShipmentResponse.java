package com.fossiles.fossilescorebackend.application.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProductShipmentResponse {
    private Long id;
    private Long distributionId;
    /** Origen de la distribución del envío (MANUAL / REPOSICION); null si el envío no tiene distribución. */
    private String distributionOrigin;
    /**
     * True si es un envío directo a kiosco: kiosco destino, sin OP ni ENVI interno, con productos y sin distribución
     * (o en una distribución MANUAL «Envío directo a kiosko…» de antes). Sale de Devoluciones.
     */
    private Boolean directKioskShipment;
    /**
     * Envío directo a un cliente de Luis Felipe (sin OP): cliente y cartera (OPV|OPC). Preparar envíos lo usa para
     * imprimirlo con el formato de Luis Felipe en vez de tratarlo como envío suelto a kiosco.
     */
    private Long directSaleCustomerId;
    private String directSaleKind;
    /** True si es un envío directo a kiosco sin distribución (withoutDistribution). */
    private Boolean withoutDistribution;
    /** True si es un envío de reposición que espera producción (faltante en bodega al crear la distribución). */
    private Boolean pendingProduction;
    /** OP (OPI/OPCK) cuando el envío no usa distribución. */
    private Long productionOrderId;
    private Long partialReleaseId;
    private String productionOrderCode;
    private String distributionNumber;
    private String shipmentNumber;
    private Long locationId;
    private String locationCode;
    private String locationName;
    private String status;
    private String notes;
    private List<PackingItemResponse> packingItems;
    /** Costo de envío asignado a este documento. */
    private BigDecimal shippingCost;
    private LocalDateTime sentAt;
    private Long sentBy;
    private LocalDateTime receivedAt;
    private Long receivedBy;
    private String receivedNotes;
    private List<ProductShipmentDetailResponse> products;
    private LocalDateTime createdAt;
    private Long createdBy;
    private String createdByName;
    /** Solicitud ENVI interna ligada a este documento, si existe. */
    private Long internalShipmentRequestId;
    /** True si Contabilidad puede generar OPI de reposición para este ENVI. */
    private Boolean canGenerateOpi;
    private LocalDateTime updatedAt;
    private Long updatedBy;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PackingItemResponse {
        private Long materialId;
        private String materialSku;
        private String materialName;
        private java.math.BigDecimal quantity;
        private java.math.BigDecimal unitPrice;
    }
}

