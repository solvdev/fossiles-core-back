package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.response.OrderHistoryResponse;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.service.OrderHistoryService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Historial de una orden o venta en línea: quién hizo qué, qué rechazó el sistema y por qué.
 * Solo lectura, para cualquier usuario con sesión (ventas, producción, materiales, bodega).
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/api/order-history")
public class OrderHistoryController {

    private final OrderHistoryService orderHistoryService;

    @GetMapping("/production-order/{id:\\d+}")
    public ResponseEntity<OrderHistoryResponse> byProductionOrder(@PathVariable Long id)
            throws ResourceNotFoundException {
        return ResponseEntity.ok(orderHistoryService.forProductionOrder(id));
    }

    @GetMapping("/online-sale/{id:\\d+}")
    public ResponseEntity<OrderHistoryResponse> byOnlineSale(@PathVariable Long id)
            throws ResourceNotFoundException {
        return ResponseEntity.ok(orderHistoryService.forOnlineSale(id));
    }

    /** Ventas en línea sin enviar y órdenes con rechazos recientes; primero las detenidas. */
    @GetMapping("/attention")
    public ResponseEntity<List<OrderHistoryResponse>> attention(
            @RequestParam(defaultValue = "7") int days) {
        return ResponseEntity.ok(orderHistoryService.attentionList(days));
    }
}
