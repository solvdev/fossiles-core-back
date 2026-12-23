package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.request.LeatherRequisitionRequest;
import com.fossiles.fossilescorebackend.application.dto.response.LeatherQueueTaskResponse;
import com.fossiles.fossilescorebackend.application.dto.response.LeatherRequisitionResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.service.LeatherRequisitionService;
import com.fossiles.fossilescorebackend.application.service.TaskLeatherDeliveryService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Requisición de cuero de Materiales. Va bajo {@code /api/leather} para que el interceptor de caché
 * del Centro de Producción la suelte después de cada entrega.
 */
@RestController
@RequestMapping("/api/leather/requisitions")
@RequiredArgsConstructor
public class LeatherRequisitionController {

    private final LeatherRequisitionService service;
    private final TaskLeatherDeliveryService taskLeatherDeliveryService;

    /** Para que Armar el día, Maquila y Tareas por mesa sepan si el cuero ya solo lo entrega Materiales. */
    @GetMapping("/mode")
    public ResponseEntity<Map<String, Boolean>> mode() {
        return ResponseEntity.ok(Map.of(
                "materialsOwnsLeather", taskLeatherDeliveryService.materialsOwnsLeather(),
                "canDeliver", taskLeatherDeliveryService.canHandleTaskLeather()));
    }

    /** Tareas pendientes con productos sin cuero, los pies² de cada uno y el stock del kardex. */
    @GetMapping("/queue")
    public ResponseEntity<LeatherQueueTaskResponse.Queue> queue() {
        return ResponseEntity.ok(service.queue());
    }

    /** Registra el vale: entrega el cuero de los productos elegidos (todo o nada). */
    @PostMapping
    public ResponseEntity<LeatherRequisitionResponse> create(@RequestBody LeatherRequisitionRequest request)
            throws BusinessException {
        return ResponseEntity.ok(service.create(request));
    }

    /** Vales registrados entre dos fechas (por defecto los últimos 7 días). */
    @GetMapping
    public ResponseEntity<List<LeatherRequisitionResponse>> list(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return ResponseEntity.ok(service.list(from, to));
    }

    @GetMapping("/{id:\\d+}")
    public ResponseEntity<LeatherRequisitionResponse> get(@PathVariable Long id) throws ResourceNotFoundException {
        return ResponseEntity.ok(service.get(id));
    }
}
