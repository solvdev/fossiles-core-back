package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.response.LeatherControlDtos.*;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.LeatherControlService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/**
 * Lecturas de Control de Cuero ya agregadas y valorizadas. Va bajo {@code /api/leather} como el resto
 * del cuero (mismo permiso y mismo invalidador de caché del Centro de Producción).
 */
@RestController
@RequestMapping("/api/leather/control")
@RequiredArgsConstructor
public class LeatherControlController {

    private final LeatherControlService service;

    /** Existencias por cuero con su valor, entradas/salidas del periodo y lo que piden las tareas. */
    @GetMapping("/overview")
    public ResponseEntity<Overview> overview(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to)
            throws BusinessException {
        return ResponseEntity.ok(service.overview(from, to));
    }

    /** Movimientos filtrados y paginados, con totales del filtro. type: ENTRADA, SALIDA, ANULADO o VIGENTES. */
    @GetMapping("/movements")
    public ResponseEntity<MovementPage> movements(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) Long materialId,
            @RequestParam(required = false) Long colorId,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) throws BusinessException {
        return ResponseEntity.ok(service.movements(from, to, materialId, colorId, type, q, page, size));
    }

    /** Kardex de un cuero con saldo inicial, saldo por línea y valor. */
    @GetMapping("/kardex/{materialId}")
    public ResponseEntity<Kardex> kardex(
            @PathVariable Long materialId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to)
            throws BusinessException {
        return ResponseEntity.ok(service.kardex(materialId, from, to));
    }

    /** OPs activas con tareas aún sin cuero y sin entrega previa: la lista del modal de entrega. */
    @GetMapping("/delivery-orders")
    public ResponseEntity<List<DeliveryOrder>> deliveryOrders() {
        return ResponseEntity.ok(service.deliveryOrders());
    }
}
