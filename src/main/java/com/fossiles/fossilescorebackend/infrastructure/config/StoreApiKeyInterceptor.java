package com.fossiles.fossilescorebackend.infrastructure.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Protege {@code /api/public/store/**}: la tienda en línea llama de servidor a servidor con la llave compartida
 * en el header {@code X-Store-Key}.
 *
 * <p>Cerrado por defecto: sin {@code app.store.api-key} configurada todo responde 503. Con llave incorrecta o
 * ausente, 401 sin detalle. La llave nunca se escribe en logs.
 */
@Component
public class StoreApiKeyInterceptor implements HandlerInterceptor {

    public static final String HEADER = "X-Store-Key";

    /** Huella de la llave configurada; null = sin configurar. */
    private final byte[] expectedDigest;

    public StoreApiKeyInterceptor(@Value("${app.store.api-key:}") String apiKey) {
        String key = apiKey == null ? "" : apiKey.trim();
        this.expectedDigest = key.isEmpty() ? null : sha256(key);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (expectedDigest == null) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return false;
        }
        String provided = request.getHeader(HEADER);
        // Se comparan huellas de largo fijo en tiempo constante: ni el contenido ni el largo de la llave se filtran.
        if (provided == null || !MessageDigest.isEqual(expectedDigest, sha256(provided))) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            return false;
        }
        return true;
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 no disponible", e);
        }
    }
}
