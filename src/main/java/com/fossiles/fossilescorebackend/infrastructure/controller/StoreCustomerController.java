package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.AbandonedRow;
import com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.Contacted;
import com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.ReviewRow;
import com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.ReviewStatus;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.store.StoreCustomerService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** Reseñas y carritos sin pagar de la tienda en línea, para el gestor. Permisos de Marketing > WhatsApp. */
@RestController
@RequestMapping("/api/store-customers")
@RequiredArgsConstructor
public class StoreCustomerController {

    private final StoreCustomerService service;

    @GetMapping("/reviews")
    public ResponseEntity<List<ReviewRow>> reviews(@RequestParam(required = false) String status) throws BusinessException {
        return ResponseEntity.ok(service.reviews(status));
    }

    @PutMapping("/reviews/{id}")
    public ResponseEntity<Void> reviewStatus(@PathVariable long id, @Valid @RequestBody ReviewStatus request) throws BusinessException {
        service.setReviewStatus(id, request.getStatus());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/abandoned")
    public ResponseEntity<List<AbandonedRow>> abandoned() throws BusinessException {
        return ResponseEntity.ok(service.abandoned());
    }

    @org.springframework.web.bind.annotation.PostMapping("/abandoned/{id}/whatsapp")
    public ResponseEntity<Void> reminder(@PathVariable long id) throws BusinessException {
        service.sendReminder(id);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/abandoned/{id}")
    public ResponseEntity<Void> contacted(@PathVariable long id, @Valid @RequestBody Contacted request) throws BusinessException {
        service.setContacted(id, request.getContacted());
        return ResponseEntity.noContent().build();
    }
}
