package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.response.KioskPromotionResponse;
import com.fossiles.fossilescorebackend.application.service.KioskPosService;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * Promociones en Ventas en línea: las que se marcaron «Venta en línea» en Kioscos > Promociones.
 * Va aparte de /api/online-sales para no vaciar la caché de ventas con cada cálculo.
 */
@RestController
@RequestMapping("/api/online-sale-promotions")
@RequiredArgsConstructor
public class OnlineSalePromotionController {

    private final KioskPosService kioskPosService;

    @GetMapping
    public ResponseEntity<List<KioskPromotionResponse>> list() {
        return ResponseEntity.ok(kioskPosService.getOnlinePromotions());
    }

    /** Calcula la promoción sobre las líneas (precio normal de cada una). Sin promotionId elige la que dé más. */
    @PostMapping("/estimate")
    public ResponseEntity<EstimateResponse> estimate(@RequestBody EstimateRequest request) throws BusinessException {
        List<KioskPosService.OnlineLine> lines = new ArrayList<>();
        if (request.getItems() != null) {
            for (Item item : request.getItems()) {
                lines.add(new KioskPosService.OnlineLine(item.getProductId(), item.getColorId(), item.getSize(),
                        item.getQuantity(), item.getUnitPrice()));
            }
        }
        KioskPosService.OnlineDiscount d = kioskPosService.estimateOnlinePromotion(lines, request.getPromotionId(),
                request.getPaymentMethod());
        EstimateResponse out = new EstimateResponse();
        out.setPromotionId(d.applies() ? d.promotionId() : null);
        out.setPromotionName(d.applies() ? d.promotionName() : null);
        out.setDiscountAmount(d.discountAmount());
        for (int i = 0; i < lines.size(); i++) {
            KioskPosService.OnlineLine line = lines.get(i);
            BigDecimal qty = line.quantity() == null || line.quantity().signum() <= 0 ? BigDecimal.ONE : line.quantity();
            BigDecimal unit = line.unitPrice() == null ? BigDecimal.ZERO : line.unitPrice();
            BigDecimal disc = i < d.lineDiscounts().size() ? d.lineDiscounts().get(i) : BigDecimal.ZERO;
            LineResult r = new LineResult();
            r.setIndex(i);
            r.setDiscountAmount(disc);
            r.setUnitPrice(unit.multiply(qty).subtract(disc).max(BigDecimal.ZERO).divide(qty, 2, RoundingMode.HALF_UP));
            r.setNote(i < d.lineNotes().size() ? d.lineNotes().get(i) : null);
            out.getLines().add(r);
        }
        return ResponseEntity.ok(out);
    }

    @Data
    public static class EstimateRequest {
        private Long promotionId;
        private String paymentMethod;
        private List<Item> items;
    }

    @Data
    public static class Item {
        private Long productId;
        private Long colorId;
        private String size;
        private BigDecimal quantity;
        private BigDecimal unitPrice;
    }

    @Data
    public static class EstimateResponse {
        private Long promotionId;
        private String promotionName;
        private BigDecimal discountAmount;
        private List<LineResult> lines = new ArrayList<>();
    }

    @Data
    public static class LineResult {
        private Integer index;
        private BigDecimal discountAmount;
        /** Precio unitario con la promoción (redondeado a centavos). */
        private BigDecimal unitPrice;
        private String note;
    }
}
