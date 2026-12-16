package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.infrastructure.service.S3StorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.multipart.MultipartFile;

import java.net.URI;
import java.util.Locale;

/**
 * Fotos de las conversaciones. Lo que manda el cliente llega a Meta con un enlace que vence en minutos: aquí se baja y
 * se guarda en S3 para que el asesor la vea en la conversación. Lo que manda el asesor también pasa por S3, porque
 * Meta descarga la imagen desde un enlace público.
 */
@Slf4j
@Service
public class WaMediaService {

    private static final String GRAPH = "https://graph.facebook.com/";
    /** WhatsApp acepta imágenes de hasta 5 MB. */
    private static final long MAX_BYTES = 5L * 1024 * 1024;

    private final WaSettingsService settings;
    private final S3StorageService s3;
    private final ObjectMapper objectMapper;
    private final RestClient http;

    public WaMediaService(WaSettingsService settings, S3StorageService s3, ObjectMapper objectMapper) {
        this.settings = settings;
        this.s3 = s3;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(8_000);
        factory.setReadTimeout(20_000);
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    /** Foto de WhatsApp por su id de media. Devuelve el enlace guardado, o null si no se pudo (el mensaje queda como texto). */
    public String saveWhatsAppImage(String mediaId) {
        if (mediaId == null || mediaId.isBlank()) {
            return null;
        }
        String token = settings.get(WaSettingsService.ACCESS_TOKEN);
        if (token == null || token.isBlank()) {
            return null;
        }
        try {
            String meta = http.get().uri(GRAPH + settings.get(WaSettingsService.GRAPH_VERSION).trim() + "/" + mediaId.trim())
                    .header("Authorization", "Bearer " + token.trim()).retrieve().body(String.class);
            JsonNode json = objectMapper.readTree(meta == null ? "{}" : meta);
            String url = json.path("url").asText("");
            if (url.isBlank()) {
                return null;
            }
            byte[] bytes = http.get().uri(URI.create(url)).header("Authorization", "Bearer " + token.trim())
                    .retrieve().body(byte[].class);
            return store(bytes, json.path("mime_type").asText("image/jpeg"));
        } catch (Exception ex) {
            log.warn("WhatsApp: no se pudo guardar la foto {}: {}", mediaId, ex.getMessage());
            return null;
        }
    }

    /** Foto de Messenger / Instagram: Meta da un enlace directo que también vence. null si no se pudo. */
    public String saveFromUrl(String url) {
        if (url == null || !url.startsWith("https://")) {
            return null;
        }
        try {
            var response = http.get().uri(URI.create(url)).retrieve().toEntity(byte[].class);
            String type = response.getHeaders().getContentType() == null ? "image/jpeg"
                    : response.getHeaders().getContentType().toString();
            return store(response.getBody(), type);
        } catch (Exception ex) {
            log.warn("Messenger/Instagram: no se pudo guardar la foto: {}", ex.getMessage());
            return null;
        }
    }

    /** Foto que el asesor adjunta al contestar. WhatsApp solo acepta JPG y PNG de hasta 5 MB. */
    public String saveUpload(MultipartFile file) throws BusinessException {
        if (file == null || file.isEmpty()) {
            throw new BusinessException("Elija una foto.");
        }
        String type = file.getContentType() == null ? "" : file.getContentType().toLowerCase(Locale.ROOT);
        if (!type.equals("image/jpeg") && !type.equals("image/png")) {
            throw new BusinessException("La foto debe ser JPG o PNG.");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new BusinessException("La foto pesa más de 5 MB: WhatsApp no la acepta.");
        }
        try {
            return s3.uploadImageBytes(file.getBytes(), type, extension(type)).getUrl();
        } catch (Exception ex) {
            log.warn("WhatsApp: no se pudo subir la foto del asesor: {}", ex.getMessage());
            throw new BusinessException("No se pudo subir la foto: " + ex.getMessage());
        }
    }

    private String store(byte[] bytes, String contentType) throws Exception {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        String type = contentType == null ? "image/jpeg" : contentType.toLowerCase(Locale.ROOT).split(";")[0].trim();
        if (!type.startsWith("image/")) {
            return null;
        }
        return s3.uploadImageBytes(bytes, type, extension(type)).getUrl();
    }

    private static String extension(String type) {
        return switch (type) {
            case "image/png" -> ".png";
            case "image/webp" -> ".webp";
            case "image/gif" -> ".gif";
            default -> ".jpg";
        };
    }
}
