package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.KioskCountDiscountService;
import com.fossiles.fossilescorebackend.application.service.KioskCountDiscountService.DiscountSheetResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/** Contabilidad > Calendario > Descuentos: diferencias de los conteos cerrados en una quincena. */
@RestController
@RequestMapping("/api/kiosk-count-calendar")
@RequiredArgsConstructor
public class KioskCountDiscountController {

    private final KioskCountDiscountService service;

    @GetMapping("/discounts")
    public ResponseEntity<DiscountSheetResponse> discounts(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) throws BusinessException {
        return ResponseEntity.ok(service.getSheet(from, to));
    }
}
