package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.KioskCountDiscountService;
import com.fossiles.fossilescorebackend.application.service.KioskCountDiscountService.DiscountListResponse;
import com.fossiles.fossilescorebackend.application.service.KioskCountDiscountService.DiscountRequest;
import com.fossiles.fossilescorebackend.application.service.KioskCountDiscountService.ReferenceResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/**
 * Contabilidad > Calendario > Descuentos: descuentos a encargadas escritos a mano por quincena de cobro, y consulta de
 * las diferencias de los conteos cerrados en esa quincena.
 */
@RestController
@RequestMapping("/api/kiosk-count-calendar/discounts")
@RequiredArgsConstructor
public class KioskCountDiscountController {

    private final KioskCountDiscountService service;

    /** {@code half}: 1 = del 1 al 15, 2 = del 16 a fin de mes. */
    @GetMapping
    public ResponseEntity<DiscountListResponse> list(@RequestParam Integer year, @RequestParam Integer month,
                                                     @RequestParam Integer half) throws BusinessException {
        return ResponseEntity.ok(service.list(year, month, half));
    }

    @PostMapping
    public ResponseEntity<DiscountListResponse> create(@RequestBody DiscountRequest request) throws BusinessException {
        return ResponseEntity.ok(service.create(request));
    }

    @PutMapping("/{id}")
    public ResponseEntity<DiscountListResponse> update(@PathVariable Long id, @RequestBody DiscountRequest request)
            throws BusinessException {
        return ResponseEntity.ok(service.update(id, request));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<DiscountListResponse> delete(@PathVariable Long id) throws BusinessException {
        return ResponseEntity.ok(service.delete(id));
    }

    /** Diferencias de los conteos cerrados entre from y to: solo consulta, no crea descuentos. */
    @GetMapping("/reference")
    public ResponseEntity<ReferenceResponse> reference(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) throws BusinessException {
        return ResponseEntity.ok(service.getReference(from, to));
    }
}
