package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.ManualJournalService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

/** Partidas contables manuales y catálogo de cuentas (Contabilidad). */
@RestController
@RequestMapping("/api/manual-journal-entries")
@RequiredArgsConstructor
public class ManualJournalController {

    private final ManualJournalService service;

    public record VoidRequest(String reason) {
    }

    @GetMapping
    public ResponseEntity<ManualJournalService.ListResponse> list(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to)
            throws BusinessException {
        return ResponseEntity.ok(service.list(from, to));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ManualJournalService.EntryView> get(@PathVariable Long id) throws BusinessException {
        return ResponseEntity.ok(service.get(id));
    }

    @PostMapping
    public ResponseEntity<ManualJournalService.EntryView> create(@RequestBody ManualJournalService.CreateRequest request)
            throws BusinessException {
        return ResponseEntity.ok(service.create(request));
    }

    @PostMapping("/{id}/void")
    public ResponseEntity<ManualJournalService.EntryView> voidEntry(@PathVariable Long id, @RequestBody VoidRequest request)
            throws BusinessException {
        return ResponseEntity.ok(service.voidEntry(id, request == null ? null : request.reason()));
    }

    @GetMapping("/accounts")
    public ResponseEntity<ManualJournalService.AccountsResponse> accounts() throws BusinessException {
        return ResponseEntity.ok(service.accounts());
    }

    @PostMapping("/accounts")
    public ResponseEntity<ManualJournalService.AccountView> createAccount(
            @RequestBody ManualJournalService.AccountRequest request) throws BusinessException {
        return ResponseEntity.ok(service.createAccount(request));
    }

    @PutMapping("/accounts/{id}")
    public ResponseEntity<ManualJournalService.AccountView> updateAccount(
            @PathVariable Long id, @RequestBody ManualJournalService.AccountRequest request) throws BusinessException {
        return ResponseEntity.ok(service.updateAccount(id, request));
    }
}
