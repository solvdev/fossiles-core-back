package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.response.ProductCostingDtos.*;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.application.service.costing.KioskCostOfSalesService;
import com.fossiles.fossilescorebackend.application.service.costing.ProductCostingService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** Costeo de productos: cuero, mano de obra, materiales, costo por producto, versiones y costo de lo vendido. */
@RestController
@RequestMapping("/api/product-costing")
@RequiredArgsConstructor
public class ProductCostingController {

    private final ProductCostingService service;
    private final KioskCostOfSalesService costOfSalesService;

    @GetMapping("/settings")
    public ResponseEntity<Settings> settings() throws BusinessException {
        return ResponseEntity.ok(service.getSettings());
    }

    /**
     * Precio promedio del cuero (lo usa la ficha de receta). Con {@code materialId}, el promedio de ese cuero.
     */
    @GetMapping("/leather-price")
    public ResponseEntity<Map<String, Object>> leatherPrice(@RequestParam(required = false) Long materialId)
            throws ResourceNotFoundException {
        return ResponseEntity.ok(materialId == null ? service.leatherPrice() : service.leatherPrice(materialId));
    }

    @PutMapping("/leather-prices")
    public ResponseEntity<Settings> saveLeatherPrices(@RequestBody LeatherPricesRequest request) throws BusinessException {
        return ResponseEntity.ok(service.saveLeatherPrices(request));
    }

    @PutMapping("/labor")
    public ResponseEntity<Settings> saveLabor(@RequestBody LaborRequest request) throws BusinessException {
        return ResponseEntity.ok(service.saveLabor(request));
    }

    @GetMapping("/products")
    public ResponseEntity<ProductsResponse> products() throws BusinessException {
        return ResponseEntity.ok(service.getProducts());
    }

    @PutMapping("/products")
    public ResponseEntity<BulkResult> updateProducts(@RequestBody ProductsBulkRequest request) throws BusinessException {
        return ResponseEntity.ok(service.updateProducts(request));
    }

    @GetMapping("/materials")
    public ResponseEntity<List<MaterialRow>> materials() throws BusinessException {
        return ResponseEntity.ok(service.getMaterials());
    }

    @PutMapping("/materials")
    public ResponseEntity<BulkResult> updateMaterials(@RequestBody MaterialsBulkRequest request) throws BusinessException {
        return ResponseEntity.ok(service.updateMaterialCosts(request));
    }

    @GetMapping("/versions")
    public ResponseEntity<List<VersionSummary>> versions() throws BusinessException {
        return ResponseEntity.ok(service.listVersions());
    }

    @PostMapping("/versions")
    public ResponseEntity<VersionSummary> saveVersion(@RequestBody(required = false) VersionRequest request)
            throws BusinessException {
        return ResponseEntity.ok(service.saveVersion(request));
    }

    @DeleteMapping("/versions/{id}")
    public ResponseEntity<Void> deleteVersion(@PathVariable Long id) throws BusinessException {
        service.deleteVersion(id);
        return ResponseEntity.noContent().build();
    }

    /** Costo de lo vendido por kiosco en [from, to]; siteId = sitio de Finanzas kioscos (opcional). */
    @GetMapping("/cost-of-sales")
    public ResponseEntity<CostOfSalesResponse> costOfSales(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) Long siteId) throws BusinessException {
        return ResponseEntity.ok(costOfSalesService.costOfSales(from, to, siteId));
    }

    /** Costo de lo vendido por producto en [from, to]; siteIds = sitios de Finanzas kioscos (vacío = todos). */
    @GetMapping("/cost-of-sales/products")
    public ResponseEntity<CostOfSalesProductsResponse> costOfSalesByProduct(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) List<Long> siteIds) throws BusinessException {
        return ResponseEntity.ok(costOfSalesService.byProduct(from, to, siteIds));
    }
}
