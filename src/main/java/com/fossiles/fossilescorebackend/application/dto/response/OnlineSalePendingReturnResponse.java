package com.fossiles.fossilescorebackend.application.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

/** CAMBIO registrado cuyo producto devuelto todavía no llega a bodega. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OnlineSalePendingReturnResponse {
    private Long returnId;
    private Long onlineSaleId;
    private String saleNumber;
    private String relatedShipmentNumber;
    private String exchangeShipmentNumber;
    /** Estado del envío del cambio; si está ANULADA, probablemente el producto ya no venga. */
    private String exchangeStatus;
    private String customerName;
    private String phone;
    private String returnReason;
    private LocalDateTime createdAt;
    private List<Line> lines;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Line {
        private Long lineId;
        private String productCode;
        private String productName;
        private String colorName;
        private String size;
        private int quantity;
        private int received;
        private int pending;
    }
}
