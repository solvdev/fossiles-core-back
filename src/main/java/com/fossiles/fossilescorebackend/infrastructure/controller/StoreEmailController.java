package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.store.StoreEmailService;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Marketing > Tienda en línea > Correos: registro de los correos enviados al cliente de la página y reenvío. */
@RestController
@RequestMapping("/api/store-site/emails")
@RequiredArgsConstructor
public class StoreEmailController {

    private final StoreEmailService emails;
    private final SecurityUtil security;

    @GetMapping
    public ResponseEntity<List<Map<String, Object>>> list(@RequestParam(required = false) String q) {
        return ResponseEntity.ok(emails.list(q));
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> body(@PathVariable long id) throws BusinessException {
        return ResponseEntity.ok(emails.body(id));
    }

    @PostMapping("/{id}/resend")
    public ResponseEntity<List<Map<String, Object>>> resend(@PathVariable long id) throws BusinessException {
        emails.resend(id, security.getCurrentUserId());
        return ResponseEntity.ok(emails.list(null));
    }
}
