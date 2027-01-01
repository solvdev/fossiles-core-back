package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaChatSaleService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Venta que cierra un asesor desde Conversaciones de WhatsApp. Está bajo /api/online-sales para que la lista de Ventas en
 * línea se refresque sola (OnlineSalesCacheInvalidator).
 */
@RestController
@RequestMapping("/api/online-sales/from-chat")
@RequiredArgsConstructor
public class OnlineSaleChatController {

    private final WaChatSaleService sales;

    @GetMapping("/contacts/{contactId}")
    public ResponseEntity<Map<String, Object>> prefill(@PathVariable long contactId) throws BusinessException {
        return ResponseEntity.ok(sales.prefill(contactId));
    }

    @GetMapping("/products/{productId}")
    public ResponseEntity<Map<String, Object>> productOptions(@PathVariable long productId) throws BusinessException {
        return ResponseEntity.ok(sales.productOptions(productId));
    }

    /** Total con la promoción vigente y el código; no guarda nada. */
    @PostMapping("/contacts/{contactId}/quote")
    public ResponseEntity<Map<String, Object>> quote(@PathVariable long contactId, @RequestBody WaChatSaleService.SaleForm form)
            throws BusinessException {
        return ResponseEntity.ok(sales.quote(contactId, form));
    }

    @PostMapping("/contacts/{contactId}/sale")
    public ResponseEntity<Map<String, Object>> create(@PathVariable long contactId, @RequestBody WaChatSaleService.SaleForm form)
            throws BusinessException {
        return ResponseEntity.ok(sales.create(contactId, form));
    }
}
