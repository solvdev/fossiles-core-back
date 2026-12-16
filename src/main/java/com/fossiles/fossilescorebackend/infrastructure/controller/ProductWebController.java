package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.DiscountRequest;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.ProductWebRequest;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.ProductWebRow;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.PublishRequest;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.PublishResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.service.store.ProductWebService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Gestor de la tienda en línea. Usa los permisos de Marketing > WhatsApp, los mismos de las fotos por color. */
@RestController
@RequestMapping("/api/product-web")
@RequiredArgsConstructor
public class ProductWebController {

    private final ProductWebService productWebService;

    @GetMapping
    public ResponseEntity<List<ProductWebRow>> list() throws BusinessException {
        return ResponseEntity.ok(productWebService.list());
    }

    @PutMapping("/{productId}")
    public ResponseEntity<ProductWebRow> save(@PathVariable Long productId, @Valid @RequestBody ProductWebRequest request)
            throws ResourceNotFoundException, BusinessException {
        return ResponseEntity.ok(productWebService.save(productId, request));
    }

    @PostMapping("/publish")
    public ResponseEntity<PublishResponse> publish(@Valid @RequestBody PublishRequest request) throws BusinessException {
        return ResponseEntity.ok(productWebService.publish(request));
    }

    @PostMapping("/discount")
    public ResponseEntity<Map<String, Integer>> discount(@Valid @RequestBody DiscountRequest request) throws BusinessException {
        return ResponseEntity.ok(Map.of("changed", productWebService.discount(request)));
    }
}
