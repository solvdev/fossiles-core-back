package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.store.StorePendingOrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Ventas en línea > pedidos de la página (tarjeta o contra entrega) que esperan confirmación con el cliente.
 * Mismo acceso que el resto de /api/online-sales (usuario autenticado; la pantalla la filtra por permiso).
 */
@RestController
@RequestMapping("/api/online-sales/store-orders")
@RequiredArgsConstructor
public class OnlineSaleStoreOrderController {

    private final StorePendingOrderService orders;
    private final com.fossiles.fossilescorebackend.application.service.whatsapp.WaStoreTemplateService templates;

    @GetMapping
    public ResponseEntity<List<Map<String, Object>>> list() {
        return ResponseEntity.ok(orders.list());
    }

    /** body: {authorization} (obligatorio con tarjeta) → crea la venta en línea. */
    @PostMapping("/{id}/confirm")
    public ResponseEntity<Map<String, Object>> confirm(@PathVariable long id, @RequestBody(required = false) Map<String, String> body)
            throws BusinessException {
        return ResponseEntity.ok(orders.confirm(id, body == null ? null : body.get("authorization")));
    }

    /** El bot le escribe al cliente pidiendo la autorización (tarjeta) o que confirme su dirección (contra entrega). */
    @PostMapping("/{id}/ask")
    public ResponseEntity<Void> ask(@PathVariable long id) throws BusinessException {
        String notReady = templates.notReady(orders.paidPending(id) ? "ASK_CARD" : "ASK_COD");
        if (notReady != null) {
            throw new BusinessException(notReady);
        }
        orders.ask(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/discard")
    public ResponseEntity<Void> discard(@PathVariable long id, @RequestBody(required = false) Map<String, String> body)
            throws BusinessException {
        orders.discard(id, body == null ? null : body.get("reason"));
        return ResponseEntity.noContent().build();
    }
}
