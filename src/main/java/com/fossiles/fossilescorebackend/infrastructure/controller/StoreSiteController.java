package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.store.StoreSiteDtos.Location;
import com.fossiles.fossilescorebackend.application.dto.store.StoreSiteDtos.SectionImage;
import com.fossiles.fossilescorebackend.application.dto.store.StoreSiteDtos.Slide;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.service.store.StoreSiteService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Gestor de la tienda en línea: portada, fotos de categorías, tiendas y ajustes. Permisos de Marketing > WhatsApp. */
@RestController
@RequestMapping("/api/store-site")
@RequiredArgsConstructor
public class StoreSiteController {

    private final StoreSiteService service;

    @GetMapping("/slides")
    public ResponseEntity<List<Slide>> slides() throws BusinessException {
        return ResponseEntity.ok(service.listSlides());
    }

    @PostMapping("/slides")
    public ResponseEntity<Slide> createSlide(@Valid @RequestBody Slide req) throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(service.saveSlide(null, req));
    }

    @PutMapping("/slides/{id}")
    public ResponseEntity<Slide> updateSlide(@PathVariable Long id, @Valid @RequestBody Slide req)
            throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(service.saveSlide(id, req));
    }

    @DeleteMapping("/slides/{id}")
    public ResponseEntity<Void> deleteSlide(@PathVariable Long id) throws BusinessException {
        service.deleteSlide(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/section-images")
    public ResponseEntity<List<SectionImage>> sectionImages() throws BusinessException {
        return ResponseEntity.ok(service.listSectionImages());
    }

    @PutMapping("/section-images")
    public ResponseEntity<SectionImage> saveSectionImage(@Valid @RequestBody SectionImage req) throws BusinessException {
        return ResponseEntity.ok(service.saveSectionImage(req));
    }

    @DeleteMapping("/section-images")
    public ResponseEntity<Void> deleteSectionImage(@RequestParam String department,
                                                   @RequestParam(required = false, defaultValue = "") String section)
            throws BusinessException {
        service.deleteSectionImage(department, section);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/locations")
    public ResponseEntity<List<Location>> locations() throws BusinessException {
        return ResponseEntity.ok(service.listLocations());
    }

    @PostMapping("/locations")
    public ResponseEntity<Location> createLocation(@Valid @RequestBody Location req)
            throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(service.saveLocation(null, req));
    }

    @PutMapping("/locations/{id}")
    public ResponseEntity<Location> updateLocation(@PathVariable Long id, @Valid @RequestBody Location req)
            throws BusinessException, ResourceNotFoundException {
        return ResponseEntity.ok(service.saveLocation(id, req));
    }

    @DeleteMapping("/locations/{id}")
    public ResponseEntity<Void> deleteLocation(@PathVariable Long id) throws BusinessException {
        service.deleteLocation(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/settings")
    public ResponseEntity<Map<String, String>> settings() throws BusinessException {
        return ResponseEntity.ok(service.getSettings());
    }

    @PutMapping("/settings")
    public ResponseEntity<Map<String, String>> saveSettings(@RequestBody Map<String, String> values) throws BusinessException {
        return ResponseEntity.ok(service.saveSettings(values));
    }
}
