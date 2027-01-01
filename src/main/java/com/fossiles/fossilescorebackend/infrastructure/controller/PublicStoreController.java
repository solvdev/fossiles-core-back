package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.CatalogResponse;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderRequest;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderResponse;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.TaxpayerRequest;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.TaxpayerResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.FelReceptorLookupService;
import com.fossiles.fossilescorebackend.application.service.store.StoreCatalogService;
import com.fossiles.fossilescorebackend.application.service.store.StoreOrderService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
@Slf4j
public class PublicStoreController {

    private final StoreCatalogService catalogService;
    private final StoreOrderService orderService;
    private final com.fossiles.fossilescorebackend.application.service.store.StorePromotionService promotionService;

    private final FelReceptorLookupService taxpayerLookup;
    private final com.fossiles.fossilescorebackend.application.service.store.StoreCustomerService customerService;
    private final com.fossiles.fossilescorebackend.application.service.whatsapp.WaOnlineCodeService onlineCodes;
    private final com.fossiles.fossilescorebackend.application.service.store.StorePendingOrderService pendingOrders;
    private final com.fossiles.fossilescorebackend.application.service.whatsapp.WaStoreOrderNotifier notifier;
    private final com.fossiles.fossilescorebackend.application.service.store.StoreEmailService emails;

    /** Nombre del NIT en SAT para que el cliente lo confirme antes de pagar. Va por POST para no dejar el NIT en los registros. */
    @PostMapping("/taxpayer")
    public ResponseEntity<TaxpayerResponse> taxpayer(@Valid @RequestBody TaxpayerRequest request) {
        try {
            return ResponseEntity.ok(new TaxpayerResponse(taxpayerLookup.lookup(request.getNit()).getCustomerName()));
        } catch (BusinessException e) {
            log.info("Tienda: consulta de NIT sin nombre: {}", e.getMessage());
            return ResponseEntity.ok(new TaxpayerResponse(null));
        }
    }

    /** Precios finales del carrito con la promoción en línea que más convenga (o el precio web). */
    @PostMapping("/quote")
    public ResponseEntity<com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.QuoteResponse> quote(
            @Valid @RequestBody com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.QuoteRequest request) {
        return ResponseEntity.ok(promotionService.quote(request.getItems(), request.getPaymentMethod(),
                request.getCustomerCode(), request.getPhone()));
    }

    /** Estado del pedido para el cliente. Pide el teléfono del pedido; va por POST para no dejarlo en los registros. */
    @PostMapping("/tracking")
    public ResponseEntity<com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.TrackingResponse> tracking(
            @Valid @RequestBody com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.TrackingRequest request) {
        var found = customerService.track(request.getOrderNumber(), request.getPhone());
        return ResponseEntity.ok(found.isFound() ? found : pendingOrders.track(request.getOrderNumber(), request.getPhone()));
    }

    /** Reseña de un producto comprado. Queda pendiente de aprobación. */
    @PostMapping("/reviews")
    public ResponseEntity<com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.ReviewResult> review(
            @Valid @RequestBody com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.ReviewRequest request) {
        return ResponseEntity.ok(new com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.ReviewResult(
                customerService.saveReview(request)));
    }

    /** Pedido que llegó al pago y no se pagó, para que venta en línea le escriba al cliente. */
    @PostMapping("/abandoned")
    public ResponseEntity<Void> abandoned(
            @Valid @RequestBody com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.AbandonedRequest request) {
        customerService.saveAbandoned(request);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/catalog")
    public ResponseEntity<CatalogResponse> catalog() {
        return ResponseEntity.ok(catalogService.getCatalog());
    }

    @PostMapping("/orders")
    public ResponseEntity<OrderResponse> createOrder(@Valid @RequestBody OrderRequest request) {
        // El pedido espera a que venta en línea lo confirme con el cliente antes de volverse venta.
        if (pendingOrders.mustWait(request)) {
            OrderResponse held = pendingOrders.hold(request);
            notifier.orderReceived(request);
            emails.orderReceived(request);
            return ResponseEntity.ok(held);
        }
        try {
            OrderResponse order = orderService.placeOrder(request);
            registerCode(request, order);
            notifier.orderReceived(request);
            emails.orderReceived(request);
            return ResponseEntity.ok(order);
        } catch (DataIntegrityViolationException e) {
            // El mismo pedido llegó dos veces a la vez: la otra petición ya creó la venta; se devuelve esa.
            return orderService.findExisting(request.getStoreOrderId().trim())
                    .map(ResponseEntity::ok)
                    .orElseThrow(() -> e);
        }
    }

    /** Liga el código de cliente a la venta para medir el remarketing. Si falla, el pedido (ya cobrado) no se pierde. */
    private void registerCode(OrderRequest request, OrderResponse order) {
        if (request.getCustomerCode() == null || request.getCustomerCode().isBlank() || order.getSaleId() == null) {
            return;
        }
        try {
            onlineCodes.registerStoreOrder(order.getSaleId(), order.getSaleNumber(), request.getCustomerCode(),
                    request.getPhone(), request.getCodeDiscount());
        } catch (RuntimeException e) {
            log.warn("Tienda: la venta {} quedó sin su código de cliente: {}", order.getSaleNumber(), e.getMessage());
        }
    }
}
