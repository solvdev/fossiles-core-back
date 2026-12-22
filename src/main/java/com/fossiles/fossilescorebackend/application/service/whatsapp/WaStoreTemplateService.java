package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Plantillas de los avisos al cliente de la tienda: las crea en Meta con el token que ya tiene Core y consulta si
 * ya están aprobadas. El texto es fijo (el mismo que arma {@link WaStoreOrderNotifier}); el nombre sale del ajuste.
 */
@Service
@RequiredArgsConstructor
public class WaStoreTemplateService {

    /** Aviso → ajuste con el nombre, texto y un ejemplo por variable (Meta lo exige para revisar). */
    private record Def(String key, String title, String nameSetting, String text, List<String> example) {
    }

    private static final List<Def> DEFS = List.of(
            new Def("ORDER", "Recibimos tu pedido", WaSettingsService.STORE_ORDER_TEMPLATE,
                    "Hola {{1}}, recibimos tu pedido {{2}} en fossilescorp.com ({{3}}). En breve te escribiremos por "
                            + "este medio para confirmarlo. ¡Gracias por tu compra!",
                    List.of("María", "W261221-C8102C99", "pago contra entrega")),
            new Def("GUIDE", "Tu pedido va en camino", WaSettingsService.STORE_GUIDE_TEMPLATE,
                    "Hola {{1}}, tu pedido {{2}} de Fossiles ya va en camino con {{3}}. Número de guía: {{4}}. "
                            + "Puedes ver cómo va en fossilescorp.com/seguimiento",
                    List.of("María", "W261221-C8102C99", "Cargo Expreso", "123456789")));

    private final WhatsAppCloudClient client;
    private final WaSettingsService settings;

    /** Cómo está cada plantilla en Meta: APPROVED, PENDING, REJECTED… o NO_EXISTE. */
    public List<Map<String, Object>> status() {
        String waba = settings.get(WaSettingsService.BUSINESS_ACCOUNT_ID).trim();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Def d : DEFS) {
            String name = settings.get(d.nameSetting()).trim();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", d.key());
            row.put("title", d.title());
            row.put("name", name);
            row.put("text", d.text());
            if (waba.isEmpty()) {
                row.put("status", "SIN_DATOS");
                row.put("detail", "Falta el ID de la cuenta de WhatsApp Business (Marketing > WhatsApp > Configuración).");
            } else if (name.isEmpty()) {
                row.put("status", "NO_EXISTE");
            } else {
                WhatsAppCloudClient.GraphResult r = client.graphGet(waba + "/message_templates?name=" + name
                        + "&fields=name,status,language,category,rejected_reason&limit=20");
                if (!r.ok()) {
                    row.put("status", "ERROR");
                    row.put("detail", r.error());
                } else {
                    JsonNode found = null;
                    for (JsonNode t : r.json().path("data")) {
                        if (name.equals(t.path("name").asText())) { // Meta busca por «contiene»: se exige el nombre exacto
                            found = t;
                            break;
                        }
                    }
                    row.put("status", found == null ? "NO_EXISTE" : found.path("status").asText("PENDING"));
                    if (found != null) {
                        row.put("category", found.path("category").asText(""));
                        String reason = found.path("rejected_reason").asText("");
                        if (!reason.isBlank() && !"NONE".equals(reason)) {
                            row.put("detail", "Motivo de Meta: " + reason);
                        }
                    }
                }
            }
            out.add(row);
        }
        return out;
    }

    /** Crea la plantilla en Meta (categoría Utilidad, español). Meta la revisa; suele tardar minutos. */
    public List<Map<String, Object>> create(String key) throws BusinessException {
        Def d = DEFS.stream().filter(x -> x.key().equalsIgnoreCase(key)).findFirst()
                .orElseThrow(() -> new BusinessException("Aviso desconocido."));
        String waba = settings.get(WaSettingsService.BUSINESS_ACCOUNT_ID).trim();
        if (waba.isEmpty()) {
            throw new BusinessException("Falta el ID de la cuenta de WhatsApp Business (Marketing > WhatsApp > Configuración).");
        }
        String name = settings.get(d.nameSetting()).trim();
        if (!name.matches("[a-z0-9_]{1,80}")) {
            throw new BusinessException("El nombre de la plantilla solo lleva minúsculas, números y guion bajo. Guárdalo primero.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("language", settings.get(WaSettingsService.STORE_TEMPLATE_LANG).trim().isEmpty()
                ? "es" : settings.get(WaSettingsService.STORE_TEMPLATE_LANG).trim());
        body.put("category", "UTILITY");
        body.put("components", List.of(Map.of("type", "BODY", "text", d.text(),
                "example", Map.of("body_text", List.of(d.example())))));
        WhatsAppCloudClient.GraphResult r = client.graphPost(waba + "/message_templates", body);
        if (!r.ok()) {
            throw new BusinessException("Meta no aceptó la plantilla. " + r.error());
        }
        return status();
    }
}
