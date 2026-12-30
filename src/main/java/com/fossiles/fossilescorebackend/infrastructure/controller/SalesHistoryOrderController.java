package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.SalesHistoryImportService;
import com.fossiles.fossilescorebackend.application.service.SalesHistoryOrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;

/**
 * Historial de ventas por Excel (meses que el sistema no tiene) y la orden de producción sugerida con él.
 * No crea órdenes: la sugerencia se abre en Órdenes de producción para revisarla y guardarla ahí.
 */
@RestController
@RequestMapping("/api/sales-history")
@RequiredArgsConstructor
public class SalesHistoryOrderController {

    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";

    private final SalesHistoryImportService importService;
    private final SalesHistoryOrderService orderService;

    @GetMapping("/periods")
    public ResponseEntity<List<SalesHistoryImportService.Period>> periods() {
        return ResponseEntity.ok(importService.listPeriods());
    }

    @DeleteMapping("/periods/{id}")
    public ResponseEntity<Void> deletePeriod(@PathVariable Long id) throws BusinessException {
        importService.deletePeriod(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/template")
    public ResponseEntity<byte[]> template() throws BusinessException {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"plantilla-ventas-del-mes.xlsx\"")
                .header(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS, "Content-Disposition")
                .contentType(MediaType.parseMediaType(XLSX))
                .body(importService.buildTemplate());
    }

    /** {@code dryRun=true} (por defecto) solo revisa el archivo; {@code dryRun=false} lo guarda y reemplaza el mes. */
    @PostMapping(value = "/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<SalesHistoryImportService.ImportResult> importFile(
            @RequestPart("file") MultipartFile file,
            @RequestParam int year,
            @RequestParam int month,
            @RequestParam(defaultValue = "true") boolean dryRun,
            @RequestPart(value = "corrections", required = false) String corrections) throws BusinessException {
        byte[] content;
        try {
            content = file.getBytes();
        } catch (IOException e) {
            throw new BusinessException("No se pudo leer el archivo subido.");
        }
        return ResponseEntity.ok(importService.importFile(year, month, file.getOriginalFilename(), content, !dryRun,
                corrections));
    }

    @GetMapping("/order-suggestion")
    public ResponseEntity<SalesHistoryOrderService.Suggestion> suggestion(
            @RequestParam int year,
            @RequestParam int month,
            @RequestParam(required = false) BigDecimal growthPercent,
            @RequestParam(required = false) BigDecimal coverageMonths,
            @RequestParam(required = false) Integer recentDays,
            @RequestParam(defaultValue = "false") boolean useRecentWhenHigher,
            @RequestParam(defaultValue = "true") boolean countKioskStock) throws BusinessException {
        return ResponseEntity.ok(orderService.suggest(year, month, growthPercent, coverageMonths, recentDays,
                useRecentWhenHigher, countKioskStock));
    }
}
