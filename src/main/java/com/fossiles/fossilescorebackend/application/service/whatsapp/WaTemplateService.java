package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Marketing > WhatsApp > Plantillas. Muestra las plantillas que hay en Meta y deja escribir plantillas nuevas en Core
 * como borrador: el borrador no sale de Core hasta que alguien lo manda a aprobación de Meta. Si ya existe una
 * plantilla con ese nombre e idioma, enviar el borrador le cambia el texto.
 * Los borradores se guardan como JSON en un ajuste interno (no necesitan tabla).
 */
@Service
@RequiredArgsConstructor
public class WaTemplateService {

    static final String DRAFTS = WaSettingsService.INTERNAL_PREFIX + "TEMPLATE_DRAFTS";
    private static final Set<String> CATEGORIES = Set.of("UTILITY", "MARKETING");
    private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*(\\d+)\\s*}}");
    private static final int MAX_DRAFTS = 50;

    private final WhatsAppCloudClient client;
    private final WaSettingsService settings;
    private final ObjectMapper mapper;

    /** Lo que hay en Meta (o el motivo por el que no se pudo consultar) y los borradores de Core. */
    public Map<String, Object> overview() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("drafts", drafts());
        String waba = settings.get(WaSettingsService.BUSINESS_ACCOUNT_ID).trim();
        if (waba.isEmpty()) {
            out.put("meta", List.of());
            out.put("error", "Falta el ID de la cuenta de WhatsApp Business (Configuración).");
            return out;
        }
        WhatsAppCloudClient.GraphResult r = client.graphGet(waba
                + "/message_templates?fields=id,name,status,language,category,rejected_reason,components&limit=200");
        if (!r.ok()) {
            out.put("meta", List.of());
            out.put("error", r.error());
            return out;
        }
        List<Map<String, Object>> meta = new ArrayList<>();
        for (JsonNode t : r.json().path("data")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.path("id").asText());
            m.put("name", t.path("name").asText());
            m.put("status", t.path("status").asText());
            m.put("language", t.path("language").asText());
            m.put("category", t.path("category").asText());
            String reason = t.path("rejected_reason").asText("");
            m.put("rejectedReason", reason.isBlank() || "NONE".equals(reason) ? null : reason);
            String body = "";
            String footer = "";
            boolean extras = false; // encabezado con imagen, botones…: Core solo edita cuerpo y pie
            for (JsonNode c : t.path("components")) {
                String type = c.path("type").asText("").toUpperCase();
                if ("BODY".equals(type)) {
                    body = c.path("text").asText("");
                } else if ("FOOTER".equals(type)) {
                    footer = c.path("text").asText("");
                } else {
                    extras = true;
                }
            }
            m.put("text", body);
            m.put("footer", footer);
            m.put("hasExtras", extras);
            meta.add(m);
        }
        meta.sort((a, b) -> String.valueOf(a.get("name")).compareTo(String.valueOf(b.get("name"))));
        out.put("meta", meta);
        return out;
    }

    /** Guarda (o actualiza) un borrador. No va a Meta. */
    public Map<String, Object> saveDraft(Map<String, Object> in) throws BusinessException {
        Map<String, Object> d = clean(in);
        List<Map<String, Object>> all = drafts();
        String id = in.get("id") == null ? "" : in.get("id").toString();
        boolean replaced = false;
        for (int i = 0; i < all.size(); i++) {
            if (id.equals(all.get(i).get("id"))) {
                d.put("id", id);
                all.set(i, d);
                replaced = true;
            }
        }
        if (!replaced) {
            if (all.size() >= MAX_DRAFTS) {
                throw new BusinessException("Hay demasiados borradores. Borra alguno que ya no uses.");
            }
            d.put("id", UUID.randomUUID().toString());
            all.add(0, d);
        }
        store(all);
        Map<String, Object> out = overview();
        out.put("savedId", d.get("id"));
        return out;
    }

    public Map<String, Object> deleteDraft(String id) {
        List<Map<String, Object>> all = drafts();
        all.removeIf(d -> id.equals(d.get("id")));
        store(all);
        return overview();
    }

    /** Manda el borrador a aprobación de Meta y lo quita de los borradores: desde ahí su estado se ve en Meta. */
    @SuppressWarnings("unchecked")
    public Map<String, Object> submit(String id) throws BusinessException {
        List<Map<String, Object>> all = drafts();
        Map<String, Object> d = all.stream().filter(x -> id.equals(x.get("id"))).findFirst()
                .orElseThrow(() -> new BusinessException("Ese borrador ya no existe."));
        String waba = settings.get(WaSettingsService.BUSINESS_ACCOUNT_ID).trim();
        if (waba.isEmpty()) {
            throw new BusinessException("Falta el ID de la cuenta de WhatsApp Business (Configuración).");
        }
        String name = (String) d.get("name");
        String language = (String) d.get("language");
        String text = (String) d.get("text");
        String footer = (String) d.get("footer");
        List<String> examples = (List<String>) d.get("examples");
        String problem = problem(name, text, footer, examples);
        if (problem != null) {
            throw new BusinessException(problem);
        }
        List<Map<String, Object>> components = new ArrayList<>();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "BODY");
        body.put("text", text);
        if (!examples.isEmpty()) {
            body.put("example", Map.of("body_text", List.of(examples)));
        }
        components.add(body);
        if (footer != null && !footer.isBlank()) {
            components.add(Map.of("type", "FOOTER", "text", footer));
        }
        WhatsAppCloudClient.GraphResult found = client.graphGet(waba + "/message_templates?name=" + name
                + "&fields=id,name,language&limit=50");
        if (!found.ok()) {
            throw new BusinessException("No se pudo consultar Meta. " + found.error());
        }
        String existingId = null;
        for (JsonNode t : found.json().path("data")) {
            if (name.equals(t.path("name").asText()) && language.equals(t.path("language").asText())) {
                existingId = t.path("id").asText();
            }
        }
        WhatsAppCloudClient.GraphResult r;
        if (existingId == null) {
            Map<String, Object> create = new LinkedHashMap<>();
            create.put("name", name);
            create.put("language", language);
            create.put("category", d.get("category"));
            create.put("components", components);
            r = client.graphPost(waba + "/message_templates", create);
        } else {
            r = client.graphPost(existingId, Map.of("components", components));
        }
        if (!r.ok()) {
            throw new BusinessException("Meta no aceptó la plantilla. " + r.error());
        }
        all.removeIf(x -> id.equals(x.get("id")));
        store(all);
        return overview();
    }

    // ─── Apoyo ──────────────────────────────────────────────────────

    /** Normaliza lo que llega del formulario. Un borrador puede estar incompleto; solo se exige al enviarlo. */
    private Map<String, Object> clean(Map<String, Object> in) throws BusinessException {
        String name = str(in.get("name")).toLowerCase().replaceAll("[\\s-]+", "_").replaceAll("[^a-z0-9_]", "");
        if (name.isEmpty()) {
            throw new BusinessException("Ponle un nombre a la plantilla (minúsculas, números y guion bajo).");
        }
        String category = str(in.get("category")).toUpperCase();
        String language = str(in.get("language"));
        List<String> examples = new ArrayList<>();
        if (in.get("examples") instanceof List<?> list) {
            for (Object o : list) {
                examples.add(cut(str(o), 200));
            }
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("name", cut(name, 80));
        d.put("category", CATEGORIES.contains(category) ? category : "UTILITY");
        d.put("language", language.matches("[a-z]{2}(_[A-Z]{2})?") ? language : "es");
        d.put("text", cut(str(in.get("text")), 1024));
        d.put("footer", cut(str(in.get("footer")), 60));
        d.put("examples", examples);
        return d;
    }

    /** Por qué Meta rechazaría el borrador, o null si está listo para enviarse. */
    static String problem(String name, String text, String footer, List<String> examples) {
        if (name == null || !name.matches("[a-z0-9_]{1,80}")) {
            return "El nombre solo lleva minúsculas, números y guion bajo.";
        }
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) {
            return "Escribe el texto del mensaje.";
        }
        int max = 0;
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        Matcher m = VARIABLE.matcher(t);
        while (m.find()) {
            int i = Integer.parseInt(m.group(1));
            seen.add(i);
            max = Math.max(max, i);
        }
        for (int i = 1; i <= max; i++) {
            if (!seen.contains(i)) {
                return "Las variables van seguidas desde {{1}}: falta {{" + i + "}}.";
            }
        }
        if (seen.contains(0)) {
            return "Las variables empiezan en {{1}}.";
        }
        if (t.startsWith("{{") || t.endsWith("}}")) {
            return "Meta no acepta que el texto empiece o termine con una variable.";
        }
        if (t.contains("\n\n\n") || t.contains("\t") || t.contains("    ")) {
            return "Meta no acepta más de dos saltos de línea seguidos, tabulaciones ni más de 4 espacios seguidos.";
        }
        if (examples == null || examples.size() < max || examples.subList(0, max).stream().anyMatch(String::isBlank)) {
            return "Escribe un ejemplo para cada variable: Meta lo pide para revisar la plantilla.";
        }
        if (footer != null && VARIABLE.matcher(footer).find()) {
            return "El pie no lleva variables.";
        }
        return null;
    }

    private List<Map<String, Object>> drafts() {
        try {
            String raw = settings.get(DRAFTS);
            if (raw == null || raw.isBlank()) {
                return new ArrayList<>();
            }
            return new ArrayList<>(mapper.readValue(raw, new TypeReference<List<Map<String, Object>>>() {
            }));
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private void store(List<Map<String, Object>> all) {
        try {
            settings.setInternal(DRAFTS, mapper.writeValueAsString(all));
        } catch (Exception e) {
            throw new IllegalStateException("No se pudo guardar el borrador", e);
        }
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString().replace("\r\n", "\n").trim();
    }

    private static String cut(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }
}
