package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.dto.response.RecipeBulkDtos.*;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.costing.RecipeBulkService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** Recetas en lote (Costeo de productos > Recetas). */
@RestController
@RequestMapping("/api/product-costing/recipes")
@RequiredArgsConstructor
public class RecipeBulkController {

    private final RecipeBulkService service;

    /** Líneas de receta activas que usan un material, o las de un producto. */
    @GetMapping("/lines")
    public ResponseEntity<List<RecipeLine>> lines(@RequestParam(required = false) Long materialId,
                                                  @RequestParam(required = false) Long productId)
            throws BusinessException {
        return ResponseEntity.ok(productId != null ? service.linesByProduct(productId)
                : service.linesByMaterial(materialId));
    }

    @GetMapping("/products")
    public ResponseEntity<List<ProductRecipeSummary>> products() throws BusinessException {
        return ResponseEntity.ok(service.products());
    }

    @PostMapping("/replace-material")
    public ResponseEntity<RecipeBulkResult> replace(@RequestBody ReplaceMaterialRequest request)
            throws BusinessException {
        return ResponseEntity.ok(service.replaceMaterial(request));
    }

    @PutMapping("/lines")
    public ResponseEntity<RecipeBulkResult> updateLines(@RequestBody UpdateLinesRequest request)
            throws BusinessException {
        return ResponseEntity.ok(service.updateLines(request));
    }

    @PostMapping("/remove-lines")
    public ResponseEntity<RecipeBulkResult> removeLines(@RequestBody RemoveLinesRequest request)
            throws BusinessException {
        return ResponseEntity.ok(service.removeLines(request));
    }

    @PostMapping("/add-material")
    public ResponseEntity<RecipeBulkResult> addMaterial(@RequestBody AddMaterialRequest request)
            throws BusinessException {
        return ResponseEntity.ok(service.addMaterial(request));
    }

    @PostMapping("/copy")
    public ResponseEntity<RecipeBulkResult> copy(@RequestBody CopyRecipeRequest request) throws BusinessException {
        return ResponseEntity.ok(service.copyRecipe(request));
    }

    @GetMapping("/leather")
    public ResponseEntity<List<LeatherRecipeRow>> leather() throws BusinessException {
        return ResponseEntity.ok(service.leatherRecipes());
    }

    @PutMapping("/leather")
    public ResponseEntity<RecipeBulkResult> updateLeather(@RequestBody LeatherBulkRequest request)
            throws BusinessException {
        return ResponseEntity.ok(service.updateLeather(request));
    }
}
