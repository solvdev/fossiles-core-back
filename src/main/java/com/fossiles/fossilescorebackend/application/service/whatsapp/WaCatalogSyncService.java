package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Catálogo nativo de WhatsApp: manda los productos del sistema al catálogo de Meta (Commerce Manager) para que el bot
 * pueda enviar tarjetas con foto, nombre y precio (product_list). Nadie carga productos a mano en Meta.
 * <p>
 * Sube lo mismo que el bot puede ofrecer y que tiene foto ({@link WaBotTools#catalogFeed()}), con el código como id.
 * Todo va «en existencia»: lo que no hay en bodega se fabrica, y al cliente no se le habla de bodega. Lo que ya no
 * se ofrece se borra del catálogo. Meta procesa el lote por su cuenta y revisa cada producto; el resultado se consulta
 * con {@link #status()}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaCatalogSyncService {

    private static final int BATCH = 1000;

    private final WaSettingsService settings;
    private final WaBotTools tools;
    private final WhatsAppCloudClient client;
    private final ObjectMapper objectMapper;

    /**
     * Tareas del bot y de los avisos (WhatsApp, correos de la tienda). Con el bot en su propio proceso, el del ERP
     * arranca con APP_JOBS_BOT=false para que no se manden dos veces. Por defecto encendidas: un solo proceso hace todo.
     */
    @org.springframework.beans.factory.annotation.Value("${app.jobs.bot:true}")
    private boolean botJobs = true;

    /** Cada 6 horas, si hay catálogo configurado (precios, fotos y productos nuevos llegan solos a WhatsApp). */
    @Scheduled(fixedDelay = 6 * 60 * 60 * 1000L, initialDelay = 10 * 60 * 1000L)
    public void scheduledSync() {
        if (!botJobs) {
            return;
        }
        if (!settings.tablesReady() || settings.get(WaSettingsService.CATALOG_ID).isBlank()
                || settings.get(WaSettingsService.ACCESS_TOKEN).isBlank()) {
            return;
        }
        Map<String, Object> result = sync();
        if (result.get("error") != null) {
            log.warn("Catálogo de WhatsApp: no se pudo sincronizar: {}", result.get("error"));
        }
    }

    public synchronized Map<String, Object> sync() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("at", LocalDateTime.now().withNano(0).toString());
        String catalogId = settings.get(WaSettingsService.CATALOG_ID).trim();
        if (catalogId.isEmpty()) {
            state.put("error", "Falta el ID del catálogo de Meta (Configuración > Conexión con Meta).");
            return state;
        }
        String link = productLink();
        if (link == null) {
            state.put("error", "Meta pide un enlace por producto: llena «Enlace de los productos» o el número visible "
                    + "de venta en línea.");
            return saveState(state);
        }

        List<Map<String, Object>> feed = tools.catalogFeed();
        List<Map<String, Object>> requests = new ArrayList<>();
        Set<String> current = new LinkedHashSet<>();
        for (Map<String, Object> p : feed) {
            String code = String.valueOf(p.get("code")).trim();
            if (code.isEmpty() || !current.add(code)) {
                continue;
            }
            requests.add(Map.of("method", "UPDATE", "data", item(p, code, link)));
        }
        Set<String> removed = new LinkedHashSet<>(tools.syncedIds());
        removed.removeAll(current);
        for (String code : removed) {
            requests.add(Map.of("method", "DELETE", "data", Map.of("id", code)));
        }

        if (requests.isEmpty()) {
            state.put("error", "No hay productos para subir: ninguno activo tiene foto y código.");
            return saveState(state);
        }
        List<String> handles = new ArrayList<>();
        for (int from = 0; from < requests.size(); from += BATCH) {
            Map<String, String> body = new LinkedHashMap<>();
            body.put("item_type", "PRODUCT_ITEM");
            body.put("allow_upsert", "true");
            try {
                body.put("requests", objectMapper.writeValueAsString(requests.subList(from, Math.min(requests.size(), from + BATCH))));
            } catch (Exception ex) {
                state.put("error", "No se pudo armar la lista de productos: " + ex.getMessage());
                return saveState(state);
            }
            WhatsAppCloudClient.GraphResult r = client.graphPostForm(catalogId + "/items_batch", body);
            if (!r.ok()) {
                state.put("error", r.error());
                state.put("handles", handles);
                return saveState(state);
            }
            r.json().path("handles").forEach(h -> handles.add(h.asText()));
        }
        settings.setInternal(WaSettingsService.CATALOG_SYNCED_IDS, String.join(",", current));
        state.put("products", current.size());
        state.put("removed", removed.size());
        state.put("handles", handles);
        return saveState(state);
    }

    /** Última sincronización y lo que Meta dice de cada lote (en proceso, terminado, productos con error). */
    public Map<String, Object> status() {
        Map<String, Object> out = new LinkedHashMap<>(lastState());
        out.put("catalogId", settings.get(WaSettingsService.CATALOG_ID).trim());
        out.put("syncedNow", tools.syncedIds().size());
        String catalogId = settings.get(WaSettingsService.CATALOG_ID).trim();
        if (catalogId.isEmpty() || !(out.get("handles") instanceof List<?> handles) || handles.isEmpty()) {
            return out;
        }
        List<Map<String, Object>> batches = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        for (Object h : handles) {
            WhatsAppCloudClient.GraphResult r = client.graphGet(catalogId + "/check_batch_request_status?handle=" + h);
            Map<String, Object> b = new LinkedHashMap<>();
            if (!r.ok()) {
                b.put("error", r.error());
                batches.add(b);
                continue;
            }
            JsonNode d = r.json().path("data").path(0);
            b.put("status", d.path("status").asText(""));
            b.put("errors", d.path("errors_total_count").asInt(0));
            b.put("warnings", d.path("warnings_total_count").asInt(0));
            batches.add(b);
            for (JsonNode e : d.path("errors")) {
                if (problems.size() < 30) {
                    problems.add(e.path("id").asText("") + ": " + e.path("message").asText(""));
                }
            }
        }
        out.put("batches", batches);
        out.put("problems", problems);
        return out;
    }

    private Map<String, Object> item(Map<String, Object> p, String code, String link) {
        String name = WaMenuImageService.display(WaBotTools.titleCase(p.get("name")));
        String category = WaBotTools.titleCase(p.get("category"));
        Object audience = p.get("audience_label");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("id", code);
        data.put("title", name);
        data.put("description", name + " · " + category + (audience == null ? "" : " para " + audience) + ". Fossiles.");
        data.put("availability", "in stock");
        data.put("condition", "new");
        data.put("brand", "Fossiles");
        BigDecimal price = (BigDecimal) p.get("sale_price");
        data.put("price", gtq(price));
        if (p.get("discounted_price") instanceof BigDecimal d && d.signum() > 0 && d.compareTo(price) < 0) {
            data.put("sale_price", gtq(d));
        }
        data.put("image_link", String.valueOf(p.get("image_url")).trim().replace(" ", "%20"));
        data.put("link", link.contains("{codigo}") ? link.replace("{codigo}", code) : link);
        return data;
    }

    private static String gtq(BigDecimal value) {
        return value.setScale(2, RoundingMode.HALF_UP).toPlainString() + " GTQ";
    }

    /** Enlace configurado (admite {codigo}) o, si no hay, el wa.me del número de venta en línea. */
    private String productLink() {
        String link = settings.get(WaSettingsService.CATALOG_LINK).trim();
        if (link.startsWith("http")) {
            return link;
        }
        String digits = settings.get(WaSettingsService.ONLINE_DISPLAY_PHONE).replaceAll("\\D", "");
        if (digits.isEmpty()) {
            return null;
        }
        return "https://wa.me/" + (digits.length() == 8 ? "502" + digits : digits);
    }

    private Map<String, Object> saveState(Map<String, Object> state) {
        try {
            settings.setInternal(WaSettingsService.CATALOG_SYNC_STATE, objectMapper.writeValueAsString(state));
        } catch (Exception ex) {
            log.debug("Catálogo de WhatsApp: no se pudo guardar el estado: {}", ex.getMessage());
        }
        return state;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> lastState() {
        String json = settings.get(WaSettingsService.CATALOG_SYNC_STATE);
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            return objectMapper.readValue(json, LinkedHashMap.class);
        } catch (Exception ex) {
            return new LinkedHashMap<>();
        }
    }
}
