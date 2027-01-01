package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.service.ProductionOrderStopService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Parar una orden de producción y dejar solo un remanente, y reanudar lo parado. Va bajo la ruta de la orden
 * para que el historial de la orden registre quién lo hizo.
 */
@RestController
@RequestMapping("/api/production-orders/{id:\\d+}/stop")
@RequiredArgsConstructor
public class ProductionOrderStopController {

    private final ProductionOrderStopService stopService;

    /** Líneas con lo pedido, lo mínimo que debe seguir y lo que está parado. */
    @GetMapping
    public ResponseEntity<ProductionOrderStopService.View> view(@PathVariable Long id)
            throws ResourceNotFoundException {
        return ResponseEntity.ok(stopService.view(id));
    }

    @PostMapping
    public ResponseEntity<ProductionOrderStopService.View> stop(
            @PathVariable Long id, @RequestBody ProductionOrderStopService.StopRequest request)
            throws ResourceNotFoundException, BusinessException {
        return ResponseEntity.ok(stopService.stop(id, request));
    }

    @PostMapping("/resume")
    public ResponseEntity<ProductionOrderStopService.View> resume(
            @PathVariable Long id, @RequestBody ProductionOrderStopService.ResumeRequest request)
            throws ResourceNotFoundException, BusinessException {
        return ResponseEntity.ok(stopService.resume(id, request));
    }
}
