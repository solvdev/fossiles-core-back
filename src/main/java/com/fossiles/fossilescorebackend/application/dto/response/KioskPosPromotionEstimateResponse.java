package com.fossiles.fossilescorebackend.application.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class KioskPosPromotionEstimateResponse {
    private BigDecimal subtotal;
    private BigDecimal discountAmount;
    private BigDecimal totalAmount;
    private Boolean autoApplied;
    private Long promotionId;
    private String promotionName;
    private BigDecimal manualDiscountPercent;
    /** Descuento por línea (mismo orden que los items enviados); solo promociones RULES. */
    private List<KioskPromotionLineDiscountResponse> lines;
    /** Promociones vigentes que casi aplican, p.ej. "Solo pagando con Tarjeta". */
    private List<String> hints;
    /** Código de cliente: si se aplicó, cuánto descontó y el mensaje para la cajera (por qué no, si no aplicó). */
    private Boolean customerCodeApplied;
    private BigDecimal customerCodeDiscount;
    private String customerCodeMessage;
    private String customerCodeName;
    /** true si el código no sirve (otro celular, vencido, usado…): la venta no puede cobrarse con él. */
    private Boolean customerCodeBlocking;
}
