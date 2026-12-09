package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.ImageOrderItem;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.ImageResponse;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.ProductWebRequest;
import com.fossiles.fossilescorebackend.application.dto.store.ProductWebDtos.ProductWebResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.service.store.ProductWebService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;

/**
 * Ficha web e imágenes por color de un producto (lo que publica la tienda en línea).
 * Mismo acceso que {@code /api/products}: usuario con sesión (JWT).
 */
@RestController
@RequestMapping("/api/product-web")
@RequiredArgsConstructor
public class ProductWebController {

    private final ProductWebService productWebService;

    @GetMapping("/{productId}")
    public ResponseEntity<ProductWebResponse> get(@PathVariable Long productId) throws ResourceNotFoundException {
        return ResponseEntity.ok(productWebService.get(productId));
    }

    @PutMapping("/{productId}")
    public ResponseEntity<ProductWebResponse> upsert(@PathVariable Long productId,
                                                     @Valid @RequestBody ProductWebRequest request)
            throws ResourceNotFoundException, BusinessException {
        return ResponseEntity.ok(productWebService.upsert(productId, request));
    }

    @PostMapping(value = "/{productId}/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<ImageResponse> addImage(@PathVariable Long productId,
                                                  @RequestPart("file") MultipartFile file,
                                                  @RequestPart(value = "thumb", required = false) MultipartFile thumb,
                                                  @RequestParam(value = "colorId", required = false) Long colorId,
                                                  @RequestParam(value = "sortOrder", required = false) Integer sortOrder,
                                                  @RequestParam(value = "legacyRef", required = false) String legacyRef)
            throws ResourceNotFoundException, BusinessException, IOException {
        return ResponseEntity.ok(productWebService.addImage(productId, file, thumb, colorId, sortOrder, legacyRef));
    }

    @PutMapping("/{productId}/images/order")
    public ResponseEntity<List<ImageResponse>> reorderImages(@PathVariable Long productId,
                                                             @RequestBody List<ImageOrderItem> order)
            throws ResourceNotFoundException, BusinessException {
        return ResponseEntity.ok(productWebService.reorderImages(productId, order));
    }

    @DeleteMapping("/images/{imageId}")
    public ResponseEntity<Void> deleteImage(@PathVariable Long imageId) throws ResourceNotFoundException {
        productWebService.deleteImage(imageId);
        return ResponseEntity.noContent().build();
    }
}
