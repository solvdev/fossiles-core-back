package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cliente mínimo de WhatsApp Cloud API (Meta Graph). Solo envía; el webhook entra por
 * {@code WhatsAppWebhookController}. Los datos (token, phone_number_id) vienen de {@link WaSettingsService}.
 */
@Slf4j
@Component
public class WhatsAppCloudClient {

    private static final String GRAPH = "https://graph.facebook.com/";

    private final WaSettingsService settings;
    private final ObjectMapper objectMapper;
    private final RestClient http;
    private final WaSocialClient social;

    public WhatsAppCloudClient(WaSettingsService settings, ObjectMapper objectMapper, WaSocialClient social) {
        this.settings = settings;
        this.objectMapper = objectMapper;
        this.social = social;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        factory.setReadTimeout(30_000);
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    public record SendResult(boolean ok, String messageId, String error) {
    }

    public SendResult sendTemplate(String phoneNumberId, String to, String templateName, String lang, List<String> params) {
        if (WaSocialClient.isSocial(to)) {
            return new SendResult(false, null, "Las plantillas son solo de WhatsApp (Facebook e Instagram no las tienen).");
        }
        Map<String, Object> template = new LinkedHashMap<>();
        template.put("name", templateName);
        template.put("language", Map.of("code", lang == null || lang.isBlank() ? "es" : lang));
        if (params != null && !params.isEmpty()) {
            List<Map<String, Object>> parameters = new ArrayList<>();
            List<Map<String, Object>> components = new ArrayList<>();
            int buttonIndex = 0;
            for (String p : params) {
                if (isButtonParam(p)) {
                    // Botón «Visitar sitio web» con URL dinámica: en Meta la URL termina en {{1}} y aquí va solo esa cola.
                    components.add(Map.of("type", "button", "sub_type", "url", "index", String.valueOf(buttonIndex++),
                            "parameters", List.of(Map.of("type", "text", "text", urlSuffix(buttonUrl(p))))));
                } else {
                    parameters.add(Map.of("type", "text", "text", sanitizeParam(p)));
                }
            }
            if (!parameters.isEmpty()) {
                components.add(0, Map.of("type", "body", "parameters", parameters));
            }
            template.put("components", components);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messaging_product", "whatsapp");
        body.put("to", to);
        body.put("type", "template");
        body.put("template", template);
        return post(phoneNumberId, body);
    }

    /** Prefijo de un parámetro de plantilla que va en el botón de URL y no en el cuerpo: {@code BTN:https://…/token}. */
    public static final String BUTTON_PREFIX = "BTN:";

    public static boolean isButtonParam(String p) {
        return p != null && p.startsWith(BUTTON_PREFIX);
    }

    public static String buttonUrl(String p) {
        return p.substring(BUTTON_PREFIX.length()).trim();
    }

    /** Lo que va después de la última «/»: la parte variable de la URL del botón (en Meta: …/garantia/{{1}}). */
    static String urlSuffix(String url) {
        int slash = url.lastIndexOf('/');
        return slash >= 0 && slash < url.length() - 1 ? url.substring(slash + 1) : url;
    }

    /**
     * Mensaje con un botón que abre un enlace (interactivo «cta_url»). Solo dentro de la ventana de 24 h; es el
     * respaldo de una plantilla con botón de URL. El texto del botón admite hasta 20 caracteres.
     */
    public SendResult sendCtaUrl(String phoneNumberId, String to, String text, String buttonText, String url) {
        if (WaSocialClient.isSocial(to)) {
            return social.sendTextWithLink(to, text, url);
        }
        Map<String, Object> interactive = new LinkedHashMap<>();
        interactive.put("type", "cta_url");
        interactive.put("body", Map.of("text", text == null ? "" : text));
        interactive.put("action", Map.of("name", "cta_url",
                "parameters", Map.of("display_text", buttonText, "url", url)));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messaging_product", "whatsapp");
        body.put("to", to);
        body.put("type", "interactive");
        body.put("interactive", interactive);
        return post(phoneNumberId, body);
    }

    /** Texto libre: solo se permite dentro de las 24 h desde el último mensaje del cliente. */
    public SendResult sendText(String phoneNumberId, String to, String text) {
        if (WaSocialClient.isSocial(to)) {
            return social.sendText(to, text);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messaging_product", "whatsapp");
        body.put("to", to);
        body.put("type", "text");
        body.put("text", Map.of("preview_url", true, "body", text == null ? "" : text));
        return post(phoneNumberId, body);
    }

    /** Imagen por enlace público (Meta la descarga); como el texto libre, solo dentro de la ventana de 24 h. */
    public SendResult sendImage(String phoneNumberId, String to, String link, String caption) {
        if (WaSocialClient.isSocial(to)) {
            return social.sendImage(to, link, caption);
        }
        Map<String, Object> image = new LinkedHashMap<>();
        image.put("link", link);
        if (caption != null && !caption.isBlank()) {
            image.put("caption", caption.length() > 1000 ? caption.substring(0, 1000) : caption);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messaging_product", "whatsapp");
        body.put("to", to);
        body.put("type", "image");
        body.put("image", image);
        return post(phoneNumberId, body);
    }

    /**
     * Catálogo nativo de WhatsApp (mensaje interactivo «product_list»): tarjetas con foto, nombre y precio que WhatsApp
     * saca del catálogo de Meta. Solo lleva los ids (código del producto). Límites: 30 productos, 10 secciones,
     * encabezado 60 y título de sección 24 caracteres.
     */
    public SendResult sendProductList(String phoneNumberId, String to, String catalogId, WaBotTools.NativeCatalog catalog,
                                      String bodyText) {
        if (WaSocialClient.isSocial(to)) {
            return new SendResult(false, null, "El catálogo de WhatsApp no existe en Facebook ni en Instagram.");
        }
        List<Map<String, Object>> sections = new ArrayList<>();
        for (WaBotTools.NativeSection section : catalog.sections()) {
            List<Map<String, Object>> items = new ArrayList<>();
            for (WaBotTools.NativeItem item : section.items()) {
                items.add(Map.of("product_retailer_id", item.retailerId()));
            }
            sections.add(Map.of("title", section.title(), "product_items", items));
        }
        Map<String, Object> interactive = new LinkedHashMap<>();
        interactive.put("type", "product_list");
        interactive.put("header", Map.of("type", "text", "text", catalog.header()));
        interactive.put("body", Map.of("text", bodyText == null || bodyText.isBlank() ? "Mira nuestros estilos 👇" : bodyText));
        interactive.put("footer", Map.of("text", "Fossiles"));
        interactive.put("action", Map.of("catalog_id", catalogId, "sections", sections));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messaging_product", "whatsapp");
        body.put("to", to);
        body.put("type", "interactive");
        body.put("interactive", interactive);
        return post(phoneNumberId, body);
    }

    /**
     * Bloquea o desbloquea a un cliente en Meta. Devuelve null si Meta lo hizo, o el motivo si no. En WhatsApp es la
     * Block Users API (solo deja bloquear a quien escribió en las últimas 24 h); Messenger / Instagram van por la página.
     */
    public String setBlocked(String phoneNumberId, String to, boolean blocked) {
        if (WaSocialClient.isSocial(to)) {
            return social.setBlocked(to, blocked);
        }
        String token = settings.get(WaSettingsService.ACCESS_TOKEN);
        if (token == null || token.isBlank()) {
            return "Falta el token de acceso de Meta (Configuración).";
        }
        if (phoneNumberId == null || phoneNumberId.isBlank()) {
            return "Falta el Phone Number ID del número (Configuración).";
        }
        String url = GRAPH + settings.get(WaSettingsService.GRAPH_VERSION).trim() + "/" + phoneNumberId.trim() + "/block_users";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("messaging_product", "whatsapp");
        body.put("block_users", List.of(Map.of("user", "+" + to)));
        try {
            String response = http.method(blocked ? HttpMethod.POST : HttpMethod.DELETE)
                    .uri(url)
                    .header("Authorization", "Bearer " + token.trim())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);
            JsonNode failed = objectMapper.readTree(response == null ? "{}" : response).path("block_users").path("failed_users");
            return failed.size() == 0 ? null : blockError(failed.path(0), response);
        } catch (RestClientResponseException ex) {
            try {
                JsonNode failed = objectMapper.readTree(ex.getResponseBodyAsString()).path("block_users").path("failed_users");
                if (failed.size() > 0) {
                    return blockError(failed.path(0), ex.getResponseBodyAsString());
                }
            } catch (Exception ignored) {
                // cuerpo sin detalle por número: se muestra el error general de Meta
            }
            return metaError(ex.getResponseBodyAsString(), ex.getStatusCode().value());
        } catch (Exception ex) {
            log.warn("WhatsApp: error al bloquear en Meta: {}", ex.getMessage());
            return "Error de conexión con Meta: " + ex.getMessage();
        }
    }

    private static String blockError(JsonNode failedUser, String response) {
        JsonNode err = failedUser.path("errors").path(0);
        if (err.path("code").asInt(0) == 131047) {
            return "Meta solo deja bloquear a quien escribió en las últimas 24 h.";
        }
        String detail = err.path("error_data").path("details").asText(err.path("message").asText(""));
        return "Meta: " + (detail.isBlank() ? response : detail);
    }

    /** Respuesta de la Graph API (o el error de Meta en «error»). */
    public record GraphResult(JsonNode json, String error) {
        public boolean ok() {
            return error == null;
        }
    }

    /** POST JSON a la Graph API, p. ej. «{catalog_id}/items_batch». */
    public GraphResult graphPost(String path, Map<String, Object> body) {
        return graph("POST", path, body);
    }

    /**
     * POST de formulario a la Graph API: cada parámetro va como campo (los que son lista u objeto, como texto JSON).
     * Es el formato que documenta Meta para «{catalog_id}/items_batch»; con cuerpo JSON no encuentra «requests».
     */
    public GraphResult graphPostForm(String path, Map<String, String> fields) {
        String token = settings.get(WaSettingsService.ACCESS_TOKEN);
        if (token == null || token.isBlank()) {
            return new GraphResult(null, "Falta el token de acceso de Meta (Configuración).");
        }
        String url = GRAPH + settings.get(WaSettingsService.GRAPH_VERSION).trim() + "/" + path;
        org.springframework.util.MultiValueMap<String, String> form = new org.springframework.util.LinkedMultiValueMap<>();
        fields.forEach(form::add);
        try {
            String response = http.post().uri(url).header("Authorization", "Bearer " + token.trim())
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form).retrieve().body(String.class);
            return new GraphResult(objectMapper.readTree(response == null ? "{}" : response), null);
        } catch (RestClientResponseException ex) {
            return new GraphResult(null, metaError(ex.getResponseBodyAsString(), ex.getStatusCode().value()));
        } catch (Exception ex) {
            log.warn("WhatsApp: error con la Graph API ({}): {}", path, ex.getMessage());
            return new GraphResult(null, "No se pudo conectar con Meta: " + ex.getMessage());
        }
    }

    /** GET a la Graph API, p. ej. «{catalog_id}/check_batch_request_status?handle=…». */
    public GraphResult graphGet(String path) {
        return graph("GET", path, null);
    }

    private GraphResult graph(String method, String path, Map<String, Object> body) {
        String token = settings.get(WaSettingsService.ACCESS_TOKEN);
        if (token == null || token.isBlank()) {
            return new GraphResult(null, "Falta el token de acceso de Meta (Configuración).");
        }
        String url = GRAPH + settings.get(WaSettingsService.GRAPH_VERSION).trim() + "/" + path;
        try {
            String response = "POST".equals(method)
                    ? http.post().uri(url).header("Authorization", "Bearer " + token.trim())
                    .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(String.class)
                    : http.get().uri(url).header("Authorization", "Bearer " + token.trim()).retrieve().body(String.class);
            return new GraphResult(objectMapper.readTree(response == null ? "{}" : response), null);
        } catch (RestClientResponseException ex) {
            return new GraphResult(null, metaError(ex.getResponseBodyAsString(), ex.getStatusCode().value()));
        } catch (Exception ex) {
            log.warn("WhatsApp: error con la Graph API ({}): {}", path, ex.getMessage());
            return new GraphResult(null, "Error de conexión con Meta: " + ex.getMessage());
        }
    }

    private SendResult post(String phoneNumberId, Map<String, Object> body) {
        String token = settings.get(WaSettingsService.ACCESS_TOKEN);
        if (token == null || token.isBlank()) {
            return new SendResult(false, null, "Falta el token de acceso de Meta (Configuración).");
        }
        if (phoneNumberId == null || phoneNumberId.isBlank()) {
            return new SendResult(false, null, "Falta el Phone Number ID del número que envía (Configuración).");
        }
        String url = GRAPH + settings.get(WaSettingsService.GRAPH_VERSION).trim() + "/" + phoneNumberId.trim() + "/messages";
        try {
            String response = http.post()
                    .uri(url)
                    .header("Authorization", "Bearer " + token.trim())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(String.class);
            JsonNode json = objectMapper.readTree(response == null ? "{}" : response);
            String id = json.path("messages").path(0).path("id").asText(null);
            return new SendResult(id != null, id, id == null ? "Meta no devolvió id: " + response : null);
        } catch (RestClientResponseException ex) {
            return new SendResult(false, null, metaError(ex.getResponseBodyAsString(), ex.getStatusCode().value()));
        } catch (Exception ex) {
            log.warn("WhatsApp: error enviando a Meta: {}", ex.getMessage());
            return new SendResult(false, null, "Error de conexión con Meta: " + ex.getMessage());
        }
    }

    private String metaError(String body, int status) {
        if (status == 401 && (body == null || !body.contains("\"message\""))) {
            // Meta a veces responde 401 sin cuerpo: casi siempre es el token temporal (24 h) que venció.
            return "Meta 401: el token de acceso venció o no es válido. Pega un token permanente de usuario del sistema.";
        }
        try {
            JsonNode err = objectMapper.readTree(body).path("error");
            String msg = err.path("message").asText("");
            String detail = err.path("error_data").path("details").asText("");
            String code = err.path("code").asText("");
            return "Meta " + status + (code.isBlank() ? "" : " (código " + code + ")") + ": " + msg
                    + (detail.isBlank() ? "" : " — " + detail);
        } catch (Exception ignored) {
            return "Meta " + status + ": " + body;
        }
    }

    /** Valida la cabecera X-Hub-Signature-256 del webhook con el App Secret. Sin App Secret configurado se rechaza. */
    public boolean validSignature(String rawBody, String signatureHeader) {
        String secret = settings.get(WaSettingsService.APP_SECRET);
        if (secret == null || secret.isBlank()) {
            return false;
        }
        if (signatureHeader == null || !signatureHeader.startsWith("sha256=")) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.trim().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            String expected = HexFormat.of().formatHex(mac.doFinal(rawBody.getBytes(StandardCharsets.UTF_8)));
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                    signatureHeader.substring(7).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            return false;
        }
    }

    /** Meta rechaza parámetros con saltos de línea, tabs o más de 4 espacios seguidos. */
    static String sanitizeParam(String value) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        return value.replaceAll("[\\r\\n\\t]+", " ").replaceAll(" {4,}", "   ").trim();
    }
}
