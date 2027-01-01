package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import io.jsonwebtoken.Jwts;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Notificaciones push a la app móvil (Firebase Cloud Messaging, API HTTP v1) cuando un cliente escribe y el bot no le
 * va a contestar, o cuando el bot pasa el chat a un asesor. Es el mismo criterio del aviso con sonido de la web.
 * <p>
 * La credencial es el JSON de la cuenta de servicio de Firebase: ajuste {@code PUSH_FCM_SERVICE_ACCOUNT} o variable de
 * entorno {@code FCM_SERVICE_ACCOUNT_JSON} (el JSON tal cual o en base64). Sin credencial, sin la tabla
 * {@code wa_push_device} (script 11) o sin teléfonos registrados no hace nada. Nunca interrumpe la entrada de mensajes:
 * se envía en un hilo aparte y los errores solo se anotan en el log.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaPushService {

    static final String ENV_CREDENTIAL = "FCM_SERVICE_ACCOUNT_JSON";
    private static final String SCOPE = "https://www.googleapis.com/auth/firebase.messaging";
    private static final int MAX_BODY = 140;

    private final JdbcTemplate jdbc;
    private final WaSettingsService settings;
    private final WaAccessGuard guard;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wa-push");
        t.setDaemon(true);
        return t;
    });

    private String cachedToken;
    private long cachedTokenUntil;
    private int cachedCredentialHash;

    private record Credential(String projectId, String clientEmail, String privateKey, String tokenUri) {
    }

    // ------------------------------------------------------------------ teléfonos registrados

    private volatile boolean tableReady;

    private boolean ready() {
        if (!tableReady) {
            tableReady = Boolean.TRUE.equals(jdbc.queryForObject("SELECT TO_REGCLASS('wa_push_device') IS NOT NULL", Boolean.class));
        }
        return tableReady;
    }

    /** La app registra su token al entrar al chat. El mismo teléfono con otro usuario cambia de dueño. */
    public Map<String, Object> register(Map<String, Object> body) throws BusinessException {
        guard.assertCanView();
        if (!ready()) {
            throw new BusinessException("Falta correr el script 11 de WhatsApp (notificaciones y etiquetas del chat).");
        }
        String token = body.get("token") == null ? "" : body.get("token").toString().trim();
        if (token.length() < 20 || token.length() > 4096) {
            throw new BusinessException("El teléfono no entregó un identificador válido para notificaciones.");
        }
        // ANDROID2 = app que ya trae el canal de avisos con el sonido propio (notif.mp3).
        String asked = String.valueOf(body.get("platform")).toUpperCase();
        String platform = "IOS".equals(asked) ? "IOS" : "ANDROID2".equals(asked) ? "ANDROID2" : "ANDROID";
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        jdbc.update("INSERT INTO wa_push_device (token, platform, user_id, created_at, last_seen_at) VALUES (?, ?, ?, ?, ?) "
                        + "ON CONFLICT (token) DO UPDATE SET platform = EXCLUDED.platform, user_id = EXCLUDED.user_id, "
                        + "last_seen_at = EXCLUDED.last_seen_at",
                token, platform, guard.currentUserId(), now, now);
        return status();
    }

    /** Al cerrar sesión en el teléfono: deja de recibir avisos. */
    public void unregister(String token) {
        if (token != null && !token.isBlank() && ready()) {
            jdbc.update("DELETE FROM wa_push_device WHERE token = ?", token.trim());
        }
    }

    public Map<String, Object> status() throws BusinessException {
        guard.assertCanView();
        Map<String, Object> out = new LinkedHashMap<>();
        boolean ready = ready();
        out.put("ready", ready);
        out.put("configured", credential() != null);
        out.put("devices", ready ? jdbc.queryForObject("SELECT COUNT(*) FROM wa_push_device", Integer.class) : 0);
        out.put("lastResult", lastResult);
        out.put("lastAt", lastAt == null ? null : lastAt.toString());
        return out;
    }

    // ------------------------------------------------------------------ avisos

    /** Mensaje de un cliente que el bot no va a contestar: queda para el asesor. */
    public void notifyInbound(long contactId, String phone, String text, boolean hasMedia) {
        String body = text == null ? "" : text.replaceAll("^\\[[^\\]]*envió[^\\]]*\\]\\s*", "").strip();
        if (hasMedia) {
            body = body.isEmpty() ? "📷 Foto" : "📷 " + body;
        }
        enqueue(contactId, phone, null, body.isEmpty() ? "Mensaje nuevo" : body);
    }

    /** El bot pasó el chat a un asesor. */
    public void notifyHandoff(long contactId) {
        enqueue(contactId, null, "Pide un asesor", "El asistente pasó esta conversación a un asesor.");
    }

    private void enqueue(long contactId, String phone, String titleSuffix, String body) {
        try {
            sender.execute(() -> {
                try {
                    send(contactId, phone, titleSuffix, body);
                } catch (Exception ex) {
                    log.warn("No se pudo enviar la notificación push del contacto {}: {}", contactId, ex.getMessage());
                }
            });
        } catch (Exception ex) {
            log.warn("No se pudo encolar la notificación push: {}", ex.getMessage());
        }
    }

    /** Lo último que respondió Firebase, para verlo en «estado» sin entrar al log del servidor. */
    private volatile String lastResult;
    private volatile java.time.LocalDateTime lastAt;

    /**
     * Aviso de prueba a todos los teléfonos registrados. Devuelve lo que respondió Firebase por cada uno, para saber si
     * el aviso no llega por el servidor (llave, API apagada, token vencido) o por el teléfono (permiso, ahorro de batería).
     */
    public Map<String, Object> test() throws BusinessException {
        guard.assertCanView();
        Map<String, Object> out = new LinkedHashMap<>();
        if (!ready()) {
            out.put("ok", false);
            out.put("message", "Falta la tabla de teléfonos (script 11).");
            return out;
        }
        List<String> tokens = jdbc.queryForList("SELECT token FROM wa_push_device", String.class);
        if (tokens.isEmpty()) {
            out.put("ok", false);
            out.put("message", "No hay ningún teléfono registrado: entra al chat de ventas en la app y acepta los avisos.");
            return out;
        }
        Credential credential = credential();
        if (credential == null) {
            out.put("ok", false);
            out.put("message", "Al servidor le falta la llave de Firebase (o no se pudo leer).");
            return out;
        }
        List<String> results;
        try {
            results = deliver(credential, tokens, "Fossiles · aviso de prueba",
                    "Si ves esto con la app cerrada, los avisos funcionan.", 0L);
        } catch (Exception ex) {
            out.put("ok", false);
            out.put("message", ex.getMessage() == null ? "No se pudo hablar con Firebase." : ex.getMessage());
            return out;
        }
        long accepted = results.stream().filter("ok"::equals).count();
        out.put("ok", accepted > 0);
        out.put("devices", tokens.size());
        out.put("accepted", accepted);
        out.put("results", results);
        out.put("message", accepted == tokens.size()
                ? "Firebase aceptó el aviso para " + accepted + (accepted == 1 ? " teléfono" : " teléfonos")
                        + ". Si no aparece con la app cerrada, es el teléfono: permiso de notificaciones o ahorro de batería."
                : "Firebase no aceptó el aviso: " + results.stream().filter(r -> !"ok".equals(r)).findFirst().orElse(""));
        return out;
    }

    private void send(long contactId, String phone, String titleSuffix, String body) throws Exception {
        if (!ready()) {
            return;
        }
        List<String> tokens = jdbc.queryForList("SELECT token FROM wa_push_device", String.class);
        Credential credential = tokens.isEmpty() ? null : credential();
        if (credential == null) {
            return;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT name, phone FROM wa_contact WHERE id = ?", contactId);
        String name = rows.isEmpty() || rows.get(0).get("name") == null ? "" : rows.get(0).get("name").toString().strip();
        String address = rows.isEmpty() || rows.get(0).get("phone") == null ? phone : rows.get(0).get("phone").toString();
        String title = name.isEmpty() ? displayPhone(address) : name;
        if (titleSuffix != null) {
            title = title + " · " + titleSuffix;
        }
        deliver(credential, tokens, title, body, contactId);
    }

    /** Manda el aviso a cada teléfono; devuelve por cada uno «ok» o lo que respondió Firebase. */
    private List<String> deliver(Credential credential, List<String> tokens, String title, String body, long contactId)
            throws Exception {
        List<String> results = new java.util.ArrayList<>();
        String text = body.length() > MAX_BODY ? body.substring(0, MAX_BODY - 1) + "…" : body;
        String accessToken;
        try {
            accessToken = accessToken(credential);
        } catch (Exception ex) {
            remember("Sin token de Google: " + shorten(ex.getMessage()));
            throw ex;
        }
        String url = "https://fcm.googleapis.com/v1/projects/" + credential.projectId() + "/messages:send";
        // Las apps viejas solo tienen el canal «chat»: si se les manda el nuevo, el aviso cae en uno sin prioridad.
        java.util.Set<String> withSound = new java.util.HashSet<>(
                jdbc.queryForList("SELECT token FROM wa_push_device WHERE platform = 'ANDROID2'", String.class));
        for (String token : tokens) {
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("token", token);
            message.put("notification", Map.of("title", title, "body", text));
            message.put("data", Map.of("type", "chat", "contactId", String.valueOf(contactId)));
            message.put("android", Map.of("priority", "HIGH", "notification",
                    Map.of("channel_id", withSound.contains(token) ? "chat_v2" : "chat",
                            "sound", withSound.contains(token) ? "notif" : "default", "tag", "chat-" + contactId)));
            message.put("apns", Map.of("payload", Map.of("aps", Map.of("sound", "default"))));
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of("message", message)),
                            StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int code = response.statusCode();
            if (code == 404 || (code == 400 && response.body() != null && response.body().contains("UNREGISTERED"))) {
                // La app se desinstaló o el token venció: ese teléfono ya no existe para Firebase.
                jdbc.update("DELETE FROM wa_push_device WHERE token = ?", token);
                results.add("El teléfono ya no está registrado en Firebase (" + code + "); vuelve a entrar al chat en la app.");
            } else if (code == 401 || code == 403) {
                cachedToken = null;
                log.warn("Firebase rechazó la credencial de notificaciones ({}): {}", code, shorten(response.body()));
                results.add("Firebase rechazó la llave (" + code + "): " + shorten(response.body()));
                break;
            } else if (code >= 300) {
                log.warn("Firebase no aceptó una notificación ({}): {}", code, shorten(response.body()));
                results.add("Firebase respondió " + code + ": " + shorten(response.body()));
            } else {
                results.add("ok");
            }
        }
        remember(results.isEmpty() ? "Sin teléfonos" : String.join(" | ", results));
        return results;
    }

    private void remember(String result) {
        lastResult = result;
        lastAt = java.time.LocalDateTime.now();
    }

    // ------------------------------------------------------------------ credencial de Firebase

    private Credential credential() {
        String raw = settings.get(WaSettingsService.PUSH_FCM_SERVICE_ACCOUNT);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(ENV_CREDENTIAL);
        }
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            String json = raw.strip();
            if (!json.startsWith("{")) {
                json = new String(Base64.getDecoder().decode(json.replaceAll("\\s", "")), StandardCharsets.UTF_8);
            }
            JsonNode node = mapper.readTree(json);
            String projectId = node.path("project_id").asText("");
            String email = node.path("client_email").asText("");
            String key = node.path("private_key").asText("");
            String tokenUri = node.path("token_uri").asText("https://oauth2.googleapis.com/token");
            if (projectId.isEmpty() || email.isEmpty() || key.isEmpty()) {
                log.warn("La credencial de Firebase no trae project_id, client_email o private_key.");
                return null;
            }
            return new Credential(projectId, email, key, tokenUri);
        } catch (Exception ex) {
            log.warn("No se pudo leer la credencial de Firebase: {}", ex.getMessage());
            return null;
        }
    }

    /** Token de acceso de Google (dura 1 h): se firma un JWT con la llave de la cuenta de servicio y se canjea. */
    private synchronized String accessToken(Credential c) throws Exception {
        int hash = (c.clientEmail() + c.privateKey()).hashCode();
        long now = System.currentTimeMillis();
        if (cachedToken != null && cachedCredentialHash == hash && now < cachedTokenUntil) {
            return cachedToken;
        }
        String pem = c.privateKey().replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "")
                .replace("\\n", "").replaceAll("\\s", "");
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        String jwt = Jwts.builder()
                .claim("iss", c.clientEmail())
                .claim("scope", SCOPE)
                // «aud» como texto simple: con claim("aud", …) esta versión de la librería lo manda como lista y Google
                // lo rechaza («Invalid JWT: Failed audience check»).
                .audience().single(c.tokenUri())
                // Margen por si el reloj del servidor va adelantado o atrasado: Google rechaza un «iat» en el futuro y
                // una vigencia de más de una hora («invalid_grant: Invalid JWT»).
                .issuedAt(new Date(now - 60_000L))
                .expiration(new Date(now + 3_000_000L))
                .signWith(key, Jwts.SIG.RS256)
                .compact();
        String form = "grant_type=" + URLEncoder.encode("urn:ietf:params:oauth:grant-type:jwt-bearer", StandardCharsets.UTF_8)
                + "&assertion=" + URLEncoder.encode(jwt, StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder(URI.create(c.tokenUri()))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() >= 300) {
            throw new IllegalStateException(explainTokenError(response.statusCode(), response.body(), c.clientEmail()));
        }
        JsonNode node = mapper.readTree(response.body());
        cachedToken = node.path("access_token").asText(null);
        if (cachedToken == null) {
            throw new IllegalStateException("Google respondió sin token de acceso.");
        }
        cachedTokenUntil = now + Math.max(60, node.path("expires_in").asLong(3600) - 120) * 1000L;
        cachedCredentialHash = hash;
        return cachedToken;
    }

    /** Lo que dijo Google al pedir el token, en palabras que digan qué hacer. */
    static String explainTokenError(int status, String body, String clientEmail) {
        String raw = body == null ? "" : body;
        String lower = raw.toLowerCase(java.util.Locale.ROOT);
        String what;
        if (lower.contains("invalid jwt signature")) {
            what = "Google no reconoce la firma: la llave guardada ya no existe en Firebase (se borró o se generó otra) o "
                    + "se pegó incompleta. Genera una llave nueva en Firebase > Configuración del proyecto > Cuentas de "
                    + "servicio > «Generar nueva clave privada» y pega el archivo completo en la configuración de avisos.";
        } else if (lower.contains("short-lived") || lower.contains("iat") || lower.contains("exp ")) {
            what = "Google rechazó la hora del token: el reloj del servidor está desfasado. Hay que sincronizar la hora del "
                    + "servidor del back.";
        } else if (lower.contains("account not found") || lower.contains("invalid_client") || lower.contains("deleted")) {
            what = "La cuenta de servicio " + clientEmail + " ya no existe o está deshabilitada en Firebase. Genera una "
                    + "llave nueva y pégala completa.";
        } else {
            what = "Revisa que la llave de Firebase sea el archivo completo de la cuenta de servicio.";
        }
        return "Google no entregó el token de acceso (" + status + "). " + what + " Respuesta de Google: " + shorten(raw);
    }

    private static String displayPhone(String phone) {
        String p = phone == null ? "" : phone;
        if (p.startsWith("fb:")) {
            return "Cliente de Facebook";
        }
        if (p.startsWith("ig:")) {
            return "Cliente de Instagram";
        }
        if (p.startsWith("502") && p.length() == 11) {
            return "+502 " + p.substring(3, 7) + " " + p.substring(7);
        }
        return p.isEmpty() ? "Cliente" : "+" + p.toLowerCase(Locale.ROOT);
    }

    private static String shorten(String text) {
        String t = text == null ? "" : text.replaceAll("\\s+", " ");
        return t.length() > 300 ? t.substring(0, 300) : t;
    }
}
