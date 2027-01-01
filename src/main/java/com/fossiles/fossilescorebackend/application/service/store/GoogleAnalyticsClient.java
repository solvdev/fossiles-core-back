package com.fossiles.fossilescorebackend.application.service.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaSettingsService;
import io.jsonwebtoken.Jwts;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * Lee reportes de Google Analytics 4 (Data API). Entra con la misma cuenta de servicio de Google que ya usa Core para
 * los avisos al teléfono: basta darle a ese correo acceso de Lector en la propiedad de Analytics y encender la
 * «Google Analytics Data API» en su proyecto de Google Cloud. Solo lee; nunca escribe en Analytics.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class GoogleAnalyticsClient {

    private static final String SCOPE = "https://www.googleapis.com/auth/analytics.readonly";
    private static final String ENV_CREDENTIAL = "FCM_SERVICE_ACCOUNT_JSON";

    private final WaSettingsService settings;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private String cachedToken;
    private long cachedTokenUntil;
    private int cachedHash;

    /** Respuesta de Google, o por qué no se pudo leer (ya en palabras para quien usa Core). */
    public record Result(JsonNode json, String error) {
        public boolean ok() {
            return error == null;
        }
    }

    private record Credential(String projectId, String clientEmail, String privateKey, String tokenUri) {
    }

    /** Correo de la cuenta de servicio (al que hay que dar acceso en Analytics), o vacío si no hay llave guardada. */
    public String serviceEmail() {
        Credential c = credential();
        return c == null ? "" : c.clientEmail();
    }

    /** Varios reportes en una sola llamada (máximo 5). */
    public Result batch(String propertyId, List<Map<String, Object>> requests) {
        Credential c = credential();
        if (c == null) {
            return new Result(null, "Falta la llave de Google en Core (la misma de los avisos al teléfono).");
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(
                            URI.create("https://analyticsdata.googleapis.com/v1beta/properties/" + propertyId + ":batchRunReports"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + accessToken(c))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(Map.of("requests", requests)), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 300) {
                return new Result(null, explain(response.statusCode(), response.body(), c));
            }
            return new Result(mapper.readTree(response.body()), null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(null, "Se interrumpió la consulta a Google Analytics.");
        } catch (Exception e) {
            log.warn("Google Analytics: {}", e.getMessage());
            return new Result(null, "No se pudo consultar Google Analytics. " + e.getMessage());
        }
    }

    static String explain(int status, String body, String email, String projectId) {
        String text = body == null ? "" : body;
        if (text.contains("SERVICE_DISABLED") || text.contains("has not been used in project") || text.contains("is disabled")) {
            return "Falta encender la «Google Analytics Data API» en Google Cloud, en el proyecto " + projectId + ".";
        }
        if (status == 403) {
            return "Google Analytics no le da permiso a Core. Agrega el correo " + email
                    + " como Lector en la propiedad (Administrar > Gestión de accesos a la propiedad).";
        }
        if (status == 400 || status == 404) {
            return "Google no reconoce ese ID de propiedad. Es el número de la propiedad, no el código que empieza con G-.";
        }
        return "Google Analytics respondió con error " + status + ".";
    }

    private static String explain(int status, String body, Credential c) {
        return explain(status, body, c.clientEmail(), c.projectId());
    }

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
            String email = node.path("client_email").asText("");
            String key = node.path("private_key").asText("");
            if (email.isEmpty() || key.isEmpty()) {
                return null;
            }
            return new Credential(node.path("project_id").asText(""), email, key,
                    node.path("token_uri").asText("https://oauth2.googleapis.com/token"));
        } catch (Exception ex) {
            log.warn("No se pudo leer la llave de Google: {}", ex.getMessage());
            return null;
        }
    }

    private synchronized String accessToken(Credential c) throws Exception {
        int hash = (c.clientEmail() + c.privateKey()).hashCode();
        long now = System.currentTimeMillis();
        if (cachedToken != null && cachedHash == hash && now < cachedTokenUntil) {
            return cachedToken;
        }
        String pem = c.privateKey().replace("-----BEGIN PRIVATE KEY-----", "").replace("-----END PRIVATE KEY-----", "")
                .replace("\\n", "").replaceAll("\\s", "");
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
        String jwt = Jwts.builder()
                .claim("iss", c.clientEmail())
                .claim("scope", SCOPE)
                // «aud» como texto simple: si va como lista, Google lo rechaza.
                .audience().single(c.tokenUri())
                .issuedAt(new Date(now - 60_000L))
                .expiration(new Date(now + 3_000_000L))
                .signWith(key, Jwts.SIG.RS256)
                .compact();
        String form = "grant_type=" + URLEncoder.encode("urn:ietf:params:oauth:grant-type:jwt-bearer", StandardCharsets.UTF_8)
                + "&assertion=" + URLEncoder.encode(jwt, StandardCharsets.UTF_8);
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(c.tokenUri()))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() >= 300) {
            throw new IllegalStateException("Google no aceptó la llave (error " + response.statusCode() + ").");
        }
        JsonNode node = mapper.readTree(response.body());
        String token = node.path("access_token").asText(null);
        if (token == null) {
            throw new IllegalStateException("Google respondió sin token de acceso.");
        }
        cachedToken = token;
        cachedTokenUntil = now + Math.max(60, node.path("expires_in").asLong(3600) - 120) * 1000L;
        cachedHash = hash;
        return token;
    }
}
