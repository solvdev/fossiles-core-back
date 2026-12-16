package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.CatalogResponse;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderRequest;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderResponse;
import com.fossiles.fossilescorebackend.application.service.store.StoreCatalogService;
import com.fossiles.fossilescorebackend.application.service.store.StoreOrderService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * API de la tienda en línea (servidor a servidor). No lleva JWT: la protege la llave compartida del header
 * {@code X-Store-Key}, que valida {@code StoreApiKeyInterceptor} para todo {@code /api/public/store/**}.
 */
@RestController
@RequestMapping("/api/public/store")
@RequiredArgsConstructor
public class PublicStoreController {

    private final StoreCatalogService catalogService;
    private final StoreOrderService orderService;
    private final com.fossiles.fossilescorebackend.application.service.store.StorePromotionService promotionService;

    /** Precios finales del carrito con la promoción en línea que más convenga (o el precio web). */
    @PostMapping("/quote")
    public ResponseEntity<com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.QuoteResponse> quote(
            @Valid @RequestBody com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.QuoteRequest request) {
        return ResponseEntity.ok(promotionService.quote(request.getItems(), request.getPaymentMethod()));
    }

    @GetMapping("/catalog")
    public ResponseEntity<CatalogResponse> catalog() {
        return ResponseEntity.ok(catalogService.getCatalog());
    }

    @PostMapping("/orders")
    public ResponseEntity<OrderResponse> createOrder(@Valid @RequestBody OrderRequest request) {
        try {
            return ResponseEntity.ok(orderService.placeOrder(request));
        } catch (DataIntegrityViolationException e) {
            // El mismo pedido llegó dos veces a la vez: la otra petición ya creó la venta; se devuelve esa.
            return orderService.findExisting(request.getStoreOrderId().trim())
                    .map(ResponseEntity::ok)
                    .orElseThrow(() -> e);
        }
    }
}
