package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.store.StoreOrderDtos.ImportResult;
import com.fossiles.fossilescorebackend.application.dto.store.StoreOrderDtos.LegacyImport;
import com.fossiles.fossilescorebackend.application.dto.store.StoreOrderDtos.OrderPage;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.store.StoreOrderListService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

/** Pedidos de la tienda en línea (página nueva y anterior). Permisos de Marketing > WhatsApp. */
@RestController
@RequestMapping("/api/store-orders")
@RequiredArgsConstructor
public class StoreOrderListController {

    private final StoreOrderListService service;

    @GetMapping
    public ResponseEntity<OrderPage> orders(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") int page) throws BusinessException {
        return ResponseEntity.ok(service.storeOrders(search, from, to, page));
    }

    @GetMapping("/legacy")
    public ResponseEntity<OrderPage> legacy(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") int page) throws BusinessException {
        return ResponseEntity.ok(service.legacyOrders(search, from, to, page));
    }

    @PostMapping("/legacy/import")
    public ResponseEntity<ImportResult> importLegacy(@Valid @RequestBody LegacyImport request) throws BusinessException {
        return ResponseEntity.ok(service.importLegacy(request.getOrders()));
    }
}
