package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Envío por Facebook Messenger e Instagram Direct (Messenger Platform, con el token de la página de Facebook).
 * <p>
 * Esos clientes no tienen celular: en {@code wa_contact.phone} / {@code wa_message.phone} va su id con prefijo
 * ({@code fb:<PSID>} o {@code ig:<IGSID>}). {@link WhatsAppCloudClient} reconoce el prefijo y manda por aquí, así el
 * bot, la cola y las respuestas de las asesoras funcionan igual sin cambiar cada llamada.
 * <p>
 * Reglas de Meta: solo se puede responder dentro de 24 h desde el último mensaje del cliente. Si Meta dice que la
 * ventana cerró, se reintenta con la etiqueta HUMAN_AGENT (respuesta de una persona hasta 7 días; Meta tiene que
 * haber aprobado ese permiso a la app). No hay plantillas ni catálogo de WhatsApp.
 */
@Slf4j
@Component
public class WaSocialClient {

    public static final String FB_PREFIX = "fb:";
    public static final String IG_PREFIX = "ig:";
    public static final String MESSENGER = "MESSENGER";
    public static final String INSTAGRAM = "INSTAGRAM";
    private static final String GRAPH = "https://graph.facebook.com/";
    /** Messenger admite 2000 caracteres por mensaje; Instagram 1000. */
    private static final int MAX_FB = 2000;
    private static final int MAX_IG = 1000;

    private final WaSettingsService settings;
    private final ObjectMapper objectMapper;
    private final RestClient http;

    public WaSocialClient(WaSettingsService settings, ObjectMapper objectMapper) {
        this.settings = settings;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        factory.setReadTimeout(30_000);
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    // ------------------------------------------------------------------ direcciones

    /** ¿Es un id de Messenger o Instagram (no un celular)? */
    public static boolean isSocial(String address) {
        return address != null && (address.startsWith(FB_PREFIX) || address.startsWith(IG_PREFIX));
    }

    /** MESSENGER / INSTAGRAM según el prefijo; null si es un celular. */
    public static String platformOf(String address) {
        if (address == null) {
            return null;
        }
        return address.startsWith(FB_PREFIX) ? MESSENGER : address.startsWith(IG_PREFIX) ? INSTAGRAM : null;
    }

    public static boolean isSocialChannel(String channel) {
        return MESSENGER.equals(channel) || INSTAGRAM.equals(channel);
    }

    /** Dirección guardada: «fb:<PSID>» o «ig:<IGSID>». */
    public static String address(String platform, String userId) {
        return (INSTAGRAM.equals(platform) ? IG_PREFIX : FB_PREFIX) + userId.trim();
    }

    static String userId(String address) {
        return address.substring(3);
    }

    /** Para mostrar: «Facebook · 123…» / «Instagram · 456…». */
    public static String label(String address) {
        String id = userId(address);
        String shortId = id.length() > 6 ? "…" + id.substring(id.length() - 6) : id;
        return (address.startsWith(IG_PREFIX) ? "Instagram" : "Facebook") + " " + shortId;
    }

    // ------------------------------------------------------------------ envío

    public WhatsAppCloudClient.SendResult sendText(String to, String text) {
        String body = text == null ? "" : text.trim();
        if (body.isEmpty()) {
            return new WhatsAppCloudClient.SendResult(false, null, "Mensaje vacío.");
        }
        WhatsAppCloudClient.SendResult first = null;
        for (String part : split(body, to.startsWith(IG_PREFIX) ? MAX_IG : MAX_FB)) {
            WhatsAppCloudClient.SendResult r = send(to, Map.of("text", part));
            if (!r.ok()) {
                return first == null ? r : new WhatsAppCloudClient.SendResult(false, first.messageId(),
                        "Se mandó solo una parte: " + r.error());
            }
            if (first == null) {
                first = r;
            }
        }
        return first;
    }

    /** Foto por enlace público; el pie va como mensaje aparte (Messenger e Instagram no tienen pie de foto). */
    public WhatsAppCloudClient.SendResult sendImage(String to, String link, String caption) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("url", link);
        if (to.startsWith(FB_PREFIX)) {
            payload.put("is_reusable", true);
        }
        WhatsAppCloudClient.SendResult r = send(to, Map.of("attachment", Map.of("type", "image", "payload", payload)));
        if (r.ok() && caption != null && !caption.isBlank()) {
            sendText(to, caption);
        }
        return r;
    }

    /** Texto con un enlace (en WhatsApp es un botón; aquí el enlace va al final del texto). */
    public WhatsAppCloudClient.SendResult sendTextWithLink(String to, String text, String url) {
        return sendText(to, (text == null ? "" : text.trim()) + (url == null ? "" : "\n" + url));
    }

    private WhatsAppCloudClient.SendResult send(String to, Map<String, Object> message) {
        WhatsAppCloudClient.SendResult r = post(to, message, false);
        if (!r.ok() && outsideWindow(r.error())) {
            // Pasaron más de 24 h: solo una persona puede contestar, con la etiqueta HUMAN_AGENT (hasta 7 días).
            WhatsAppCloudClient.SendResult tagged = post(to, message, true);
            return tagged.ok() ? tagged : new WhatsAppCloudClient.SendResult(false, null, r.error()
                    + " · Con etiqueta de asesor (HUMAN_AGENT) también falló: " + tagged.error());
        }
        return r;
    }

    private WhatsAppCloudClient.SendResult post(String to, Map<String, Object> message, boolean humanAgent) {
        String token = pageToken();
        if (token.isBlank()) {
            return new WhatsAppCloudClient.SendResult(false, null, "Falta el token de la página de Facebook (Configuración > Facebook e Instagram).");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("recipient", Map.of("id", userId(to)));
        if (humanAgent) {
            body.put("messaging_type", "MESSAGE_TAG");
            body.put("tag", "HUMAN_AGENT");
        } else {
            body.put("messaging_type", "RESPONSE");
        }
        body.put("message", message);
        String url = GRAPH + version() + "/" + sender(to) + "/messages";
        try {
            String response = http.post().uri(url).header("Authorization", "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(String.class);
            JsonNode json = objectMapper.readTree(response == null ? "{}" : response);
            String id = json.path("message_id").asText(null);
            return new WhatsAppCloudClient.SendResult(id != null, id, id == null ? "Meta no devolvió id: " + response : null);
        } catch (RestClientResponseException ex) {
            return new WhatsAppCloudClient.SendResult(false, null, metaError(ex.getResponseBodyAsString(), ex.getStatusCode().value()));
        } catch (Exception ex) {
            log.warn("Messenger/Instagram: error enviando a Meta: {}", ex.getMessage());
            return new WhatsAppCloudClient.SendResult(false, null, "Error de conexión con Meta: " + ex.getMessage());
        }
    }

    /**
     * Quién envía: la página de Facebook (también para Instagram, que va por la página a la que está ligada). Sin id de
     * página configurado, «me» (la página dueña del token).
     */
    private String sender(String to) {
        String page = settings.get(WaSettingsService.FB_PAGE_ID).trim();
        return page.isEmpty() ? "me" : page;
    }

    /** Bloquea o desbloquea en Messenger / Instagram (Moderate Conversations API). null = Meta lo hizo. */
    public String setBlocked(String to, boolean blocked) {
        String token = pageToken();
        if (token.isBlank()) {
            return "Falta el token de la página de Facebook (Configuración > Facebook e Instagram).";
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("user_ids", List.of(Map.of("id", userId(to))));
        body.put("actions", List.of(blocked ? "block_user" : "unblock_user"));
        try {
            String response = http.post().uri(GRAPH + version() + "/" + sender(to) + "/moderate_conversations")
                    .header("Authorization", "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(String.class);
            boolean ok = objectMapper.readTree(response == null ? "{}" : response).path("success").asBoolean(false);
            return ok ? null : "Meta no lo aceptó: " + response;
        } catch (RestClientResponseException ex) {
            return metaError(ex.getResponseBodyAsString(), ex.getStatusCode().value());
        } catch (Exception ex) {
            log.warn("Messenger/Instagram: error al bloquear en Meta: {}", ex.getMessage());
            return "Error de conexión con Meta: " + ex.getMessage();
        }
    }

    /** Nombre del perfil (solo para mostrar en Conversaciones); null si Meta no lo da. */
    public String profileName(String address) {
        String token = pageToken();
        if (token.isBlank()) {
            return null;
        }
        boolean ig = address.startsWith(IG_PREFIX);
        String url = GRAPH + version() + "/" + userId(address) + "?fields=" + (ig ? "name,username" : "first_name,last_name");
        try {
            String response = http.get().uri(url).header("Authorization", "Bearer " + token).retrieve().body(String.class);
            JsonNode json = objectMapper.readTree(response == null ? "{}" : response);
            String name = ig ? json.path("name").asText("") : (json.path("first_name").asText("") + " " + json.path("last_name").asText("")).trim();
            if (name.isBlank() && ig && !json.path("username").asText("").isBlank()) {
                name = "@" + json.path("username").asText();
            }
            return name.isBlank() ? null : name;
        } catch (Exception ex) {
            log.debug("Messenger/Instagram: sin perfil de {}: {}", address, ex.getMessage());
            return null;
        }
    }

    /** Prueba la conexión: tipo y permisos del token, página dueña y su Instagram. */
    public Map<String, Object> check() {
        Map<String, Object> out = new LinkedHashMap<>();
        String token = rawToken();
        if (token.isBlank()) {
            out.put("ok", false);
            out.put("error", "Falta el token de la página.");
            return out;
        }
        cachedRaw = null; // que «Probar conexión» vuelva a sacar el token de la página
        // 1) debug_token: qué es el token y qué permisos trae. No pide pages_read_engagement, así que siempre contesta.
        List<String> warnings = new ArrayList<>();
        List<String> scopes = new ArrayList<>();
        String tokenPageId = null;
        try {
            String response = http.get().uri(GRAPH + version() + "/debug_token?input_token={t}", token)
                    .header("Authorization", "Bearer " + token).retrieve().body(String.class);
            JsonNode data = objectMapper.readTree(response == null ? "{}" : response).path("data");
            if (!data.path("is_valid").asBoolean(false)) {
                out.put("ok", false);
                out.put("error", "Meta dice que el token no es válido o ya venció"
                        + (data.path("error").path("message").isMissingNode() ? "." : ": " + data.path("error").path("message").asText())
                        + " Genera uno nuevo y pégalo otra vez.");
                return out;
            }
            data.path("scopes").forEach(s -> scopes.add(s.asText()));
            String type = data.path("type").asText("");
            tokenPageId = data.path("profile_id").asText(null);
            out.put("tokenType", type);
            out.put("scopes", scopes);
            if (!"PAGE".equalsIgnoreCase(type)) {
                // Token de usuario o de usuario del sistema: se usa para sacar el de la página configurada.
                String pageId = settings.get(WaSettingsService.FB_PAGE_ID).trim();
                if (pageId.isBlank()) {
                    out.put("ok", false);
                    out.put("error", "El token es de " + ("SYSTEM_USER".equalsIgnoreCase(type) ? "un usuario del sistema" : "un usuario")
                            + ": escribe el «Id de la página de Facebook» para sacar de ahí el token de la página.");
                    return out;
                }
                String derived = derivePageToken(token, pageId);
                if (derived == null || derived.equals(token)) {
                    out.put("ok", false);
                    out.put("error", "El token es de " + ("SYSTEM_USER".equalsIgnoreCase(type) ? "un usuario del sistema" : "un usuario")
                            + ", pero con él no se pudo sacar el token de la página " + pageId
                            + ". Revisa que ese usuario tenga la página asignada (control total) y que el token traiga pages_show_list y pages_manage_metadata.");
                    return out;
                }
                out.put("derivedFrom", type);
                token = derived;
            }
            if (!scopes.contains("pages_messaging")) {
                warnings.add("Falta el permiso pages_messaging: sin él no se pueden mandar mensajes.");
            }
            if (settings.getBool(WaSettingsService.INSTAGRAM_ENABLED) && !scopes.contains("instagram_manage_messages")) {
                warnings.add("Instagram está encendido pero falta el permiso instagram_manage_messages.");
            }
            String configured = settings.get(WaSettingsService.FB_PAGE_ID).trim();
            if (tokenPageId != null && !configured.isBlank() && !configured.equals(tokenPageId)) {
                warnings.add("El token es de la página " + tokenPageId + ", pero en «Id de la página» dice " + configured + ".");
            }
            // Con el id de app equivocado, lo que manda el sistema regresa como eco y parece que contestó una asesora.
            String tokenApp = data.path("app_id").asText("");
            out.put("appId", tokenApp);
            out.put("appName", data.path("application").asText(null));
            String configuredApp = settings.get(WaSettingsService.META_APP_ID).trim();
            if (!tokenApp.isBlank() && !configuredApp.equals(tokenApp)) {
                warnings.add("El token es de la app «" + data.path("application").asText("") + "» (id " + tokenApp + "), pero en «Id de la app de Meta» dice "
                        + (configuredApp.isBlank() ? "nada" : configuredApp) + ": pon " + tokenApp + ".");
            }
        } catch (RestClientResponseException ex) {
            // Si Meta no deja revisar el token, se sigue con la lectura de la página.
            log.warn("debug_token falló: {}", metaError(ex.getResponseBodyAsString(), ex.getStatusCode().value()));
        } catch (Exception ex) {
            out.put("ok", false);
            out.put("error", "Error de conexión con Meta: " + ex.getMessage());
            return out;
        }

        // 2) Nombre de la página e Instagram ligado: esto sí pide pages_read_engagement. Mandar mensajes no.
        try {
            String response = http.get().uri(GRAPH + version() + "/me?fields=id,name,instagram_business_account")
                    .header("Authorization", "Bearer " + token).retrieve().body(String.class);
            JsonNode json = objectMapper.readTree(response == null ? "{}" : response);
            out.put("pageId", json.path("id").asText(tokenPageId));
            out.put("pageName", json.path("name").asText(null));
            out.put("instagramId", json.path("instagram_business_account").path("id").asText(null));
        } catch (RestClientResponseException ex) {
            if (scopes.isEmpty() && tokenPageId == null) {
                out.put("ok", false);
                out.put("error", metaError(ex.getResponseBodyAsString(), ex.getStatusCode().value()));
                return out;
            }
            out.put("pageId", tokenPageId);
            warnings.add("No se pudo leer el nombre de la página ni su Instagram porque el token no trae pages_read_engagement"
                    + (scopes.contains("pages_read_engagement") ? " (aunque aparece en los permisos: revisa que la página esté elegida al generar el token)" : "")
                    + ". Para mandar mensajes no hace falta; el id de Instagram lo puedes copiar de Meta.");
        } catch (Exception ex) {
            out.put("ok", false);
            out.put("error", "Error de conexión con Meta: " + ex.getMessage());
            return out;
        }
        out.put("ok", true);
        if (!warnings.isEmpty()) {
            out.put("warning", String.join(" ", warnings));
        }
        return out;
    }

    /** El token tal como está en Configuración (de página, de usuario o de usuario del sistema). */
    private String rawToken() {
        String token = settings.get(WaSettingsService.FB_PAGE_TOKEN);
        if (token == null || token.isBlank()) {
            token = settings.get(WaSettingsService.ACCESS_TOKEN);
        }
        return token == null ? "" : token.trim();
    }

    private volatile String cachedRaw;
    private volatile String cachedPageToken;
    private volatile long cachedAt;

    /**
     * Token de página para la API de mensajes. Si en Configuración pegaron el token del usuario del sistema (el permanente
     * del negocio), se saca de ahí el de la página configurada; un token de página sacado de uno permanente tampoco vence.
     */
    private String pageToken() {
        String raw = rawToken();
        if (raw.isBlank()) {
            return "";
        }
        String pageId = settings.get(WaSettingsService.FB_PAGE_ID).trim();
        String key = raw + "|" + pageId;
        if (key.equals(cachedRaw) && System.currentTimeMillis() - cachedAt < 3_600_000L) {
            return cachedPageToken;
        }
        String resolved = derivePageToken(raw, pageId);
        if (resolved != null) {
            cachedRaw = key;
            cachedPageToken = resolved;
            cachedAt = System.currentTimeMillis();
            return resolved;
        }
        return raw;
    }

    /** Token de página derivado; el mismo token si ya es de página; null si no se pudo averiguar (se reintenta luego). */
    private String derivePageToken(String raw, String pageId) {
        try {
            String debug = http.get().uri(GRAPH + version() + "/debug_token?input_token={t}", raw)
                    .header("Authorization", "Bearer " + raw).retrieve().body(String.class);
            String type = objectMapper.readTree(debug == null ? "{}" : debug).path("data").path("type").asText("");
            if ("PAGE".equalsIgnoreCase(type) || pageId.isBlank()) {
                return raw;
            }
            String response = http.get().uri(GRAPH + version() + "/" + pageId + "?fields=access_token")
                    .header("Authorization", "Bearer " + raw).retrieve().body(String.class);
            String pageToken = objectMapper.readTree(response == null ? "{}" : response).path("access_token").asText("");
            return pageToken.isBlank() ? null : pageToken;
        } catch (RestClientResponseException ex) {
            log.warn("No se pudo sacar el token de la página {}: {}", pageId, metaError(ex.getResponseBodyAsString(), ex.getStatusCode().value()));
            return null;
        } catch (Exception ex) {
            log.warn("No se pudo sacar el token de la página {}: {}", pageId, ex.getMessage());
            return null;
        }
    }

    private String version() {
        return settings.get(WaSettingsService.GRAPH_VERSION).trim();
    }

    /** Error 10 / subcódigo 2018278 (o el texto «outside of allowed window»): pasó la ventana de 24 h. */
    private static boolean outsideWindow(String error) {
        return error != null && (error.contains("2018278") || error.toLowerCase().contains("outside of allowed window")
                || error.toLowerCase().contains("fuera del periodo"));
    }

    private String metaError(String body, int status) {
        try {
            JsonNode err = objectMapper.readTree(body).path("error");
            String msg = err.path("message").asText("");
            int code = err.path("code").asInt(0);
            int sub = err.path("error_subcode").asInt(0);
            return "Meta " + status + ": " + msg + (code > 0 ? " (código " + code + (sub > 0 ? "/" + sub : "") + ")" : "");
        } catch (Exception ignored) {
            return "Meta " + status + ": " + body;
        }
    }

    /** Parte un texto largo por párrafos o líneas para no pasar el límite de cada red. */
    static List<String> split(String text, int max) {
        List<String> out = new ArrayList<>();
        String rest = text;
        while (rest.length() > max) {
            int cut = rest.lastIndexOf("\n\n", max);
            if (cut < max / 2) {
                cut = rest.lastIndexOf('\n', max);
            }
            if (cut < max / 2) {
                cut = rest.lastIndexOf(' ', max);
            }
            if (cut < max / 2) {
                cut = max;
            }
            out.add(rest.substring(0, cut).trim());
            rest = rest.substring(cut).trim();
        }
        if (!rest.isEmpty()) {
            out.add(rest);
        }
        return out;
    }
}
