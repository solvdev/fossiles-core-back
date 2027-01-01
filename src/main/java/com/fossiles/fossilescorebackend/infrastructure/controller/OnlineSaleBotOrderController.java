package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaOrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Ventas en línea > pedidos que tomó el bot de WhatsApp y esperan que un asesor confirme el pago.
 * Mismo acceso que el resto de /api/online-sales (usuario autenticado; la pantalla la filtra por permiso).
 */
@RestController
@RequestMapping("/api/online-sales/bot-orders")
@RequiredArgsConstructor
public class OnlineSaleBotOrderController {

    private final WaOrderService orders;

    @GetMapping
    public ResponseEntity<List<Map<String, Object>>> list(@RequestParam(required = false) String status) {
        return ResponseEntity.ok(orders.list(status));
    }

    /** body: {reference, paymentMethod?} → crea la venta en línea. */
    @PostMapping("/{id}/confirm")
    public ResponseEntity<Map<String, Object>> confirm(@PathVariable long id, @RequestBody Map<String, String> body)
            throws BusinessException {
        return ResponseEntity.ok(orders.confirm(id, body.get("paymentMethod"), body.get("reference")));
    }

    /** Le escribe al cliente pidiéndole el número de boleta, transferencia o autorización que falta. */
    @PostMapping("/{id}/ask")
    public ResponseEntity<Void> ask(@PathVariable long id) throws BusinessException {
        orders.askPayment(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/discard")
    public ResponseEntity<Void> discard(@PathVariable long id, @RequestBody(required = false) Map<String, String> body)
            throws BusinessException {
        orders.discard(id, body == null ? null : body.get("reason"));
        return ResponseEntity.noContent().build();
    }
}
