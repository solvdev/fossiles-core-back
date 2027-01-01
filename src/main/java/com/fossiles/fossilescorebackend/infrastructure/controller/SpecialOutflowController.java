package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.SpecialOutflowService;
import com.fossiles.fossilescorebackend.application.service.SpecialOutflowService.CreateRequest;
import com.fossiles.fossilescorebackend.application.service.SpecialOutflowService.ListResponse;
import com.fossiles.fossilescorebackend.application.service.SpecialOutflowService.Options;
import com.fossiles.fossilescorebackend.application.service.SpecialOutflowService.Outflow;
import com.fossiles.fossilescorebackend.application.service.SpecialOutflowService.ReturnRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/**
 * Inventarios › Salidas especiales de Bodega PT y Devoluciones. {@code /api/special-outflows} es la pantalla web
 * (con usuario y permiso); {@code /api/public/special-outflows} es la app de bodega, que no inicia sesión.
 */
@RestController
@RequiredArgsConstructor
public class SpecialOutflowController {

    private final SpecialOutflowService service;

    @GetMapping("/api/special-outflows")
    public ResponseEntity<ListResponse> list(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to)
            throws BusinessException {
        return ResponseEntity.ok(service.list(from, to));
    }

    @GetMapping("/api/special-outflows/options")
    public ResponseEntity<Options> options() throws BusinessException {
        return ResponseEntity.ok(service.options());
    }

    @PostMapping("/api/special-outflows")
    public ResponseEntity<Outflow> create(@RequestBody CreateRequest request) throws BusinessException {
        return ResponseEntity.ok(service.create(request));
    }

    @PostMapping("/api/special-outflows/{id}/return")
    public ResponseEntity<Outflow> registerReturn(@PathVariable Long id, @RequestBody ReturnRequest request)
            throws BusinessException {
        return ResponseEntity.ok(service.registerReturn(id, request));
    }

    // ───────────────────────── app de bodega ─────────────────────────

    @GetMapping("/api/public/special-outflows/options")
    public ResponseEntity<Options> appOptions() throws BusinessException {
        return ResponseEntity.ok(service.optionsForApp());
    }

    @GetMapping("/api/public/special-outflows")
    public ResponseEntity<List<Outflow>> appRecent() {
        return ResponseEntity.ok(service.recentForApp());
    }

    @PostMapping("/api/public/special-outflows")
    public ResponseEntity<Outflow> appCreate(@RequestBody CreateRequest request) throws BusinessException {
        return ResponseEntity.ok(service.createFromApp(request));
    }

    @PostMapping("/api/public/special-outflows/{id}/return")
    public ResponseEntity<Outflow> appRegisterReturn(@PathVariable Long id, @RequestBody ReturnRequest request)
            throws BusinessException {
        return ResponseEntity.ok(service.registerReturnFromApp(id, request));
    }
}
