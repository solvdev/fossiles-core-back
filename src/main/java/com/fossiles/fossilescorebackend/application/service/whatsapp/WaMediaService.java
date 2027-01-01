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
 * Fotos y notas de voz de las conversaciones. Lo que manda el cliente llega a Meta con un enlace que vence en minutos: aquí se baja y
 * se guarda en S3 para que el asesor la vea en la conversación. Lo que manda el asesor también pasa por S3, porque
 * Meta descarga la imagen desde un enlace público.
 */
@Slf4j
@Service
public class WaMediaService {

    private static final String GRAPH = "https://graph.facebook.com/";
    /** WhatsApp acepta imágenes de hasta 5 MB. */
    private static final long MAX_BYTES = 5L * 1024 * 1024;
    /** WhatsApp acepta audios de hasta 16 MB. */
    private static final long MAX_AUDIO_BYTES = 16L * 1024 * 1024;

    /** Nota de voz ya bajada: url = enlace guardado (null si no se pudo subir); bytes y mime sirven para transcribirla. */
    public record Audio(String url, byte[] bytes, String mime) {
    }

    private record Fetched(byte[] bytes, String mime) {
    }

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
        try {
            Fetched f = fetchWhatsApp(mediaId, "image/jpeg");
            return f == null ? null : store(f.bytes(), f.mime());
        } catch (Exception ex) {
            log.warn("WhatsApp: no se pudo guardar la foto {}: {}", mediaId, ex.getMessage());
            return null;
        }
    }

    /** Nota de voz de WhatsApp por su id de media, o null si no se pudo bajar. */
    public Audio saveWhatsAppAudio(String mediaId) {
        try {
            Fetched f = fetchWhatsApp(mediaId, "audio/ogg");
            return f == null ? null : audio(f.bytes(), f.mime());
        } catch (Exception ex) {
            log.warn("WhatsApp: no se pudo bajar el audio {}: {}", mediaId, ex.getMessage());
            return null;
        }
    }

    /** Audio de Messenger / Instagram (enlace directo que vence), o null si no se pudo bajar. */
    public Audio saveAudioFromUrl(String url) {
        if (url == null || !url.startsWith("https://")) {
            return null;
        }
        try {
            var response = http.get().uri(URI.create(url)).retrieve().toEntity(byte[].class);
            String type = response.getHeaders().getContentType() == null ? "audio/mp4"
                    : response.getHeaders().getContentType().toString();
            // Meta a veces contesta «video/mp4» para una nota de voz: el archivo es el mismo.
            return audio(response.getBody(), type.toLowerCase(Locale.ROOT).startsWith("video/mp4") ? "audio/mp4" : type);
        } catch (Exception ex) {
            log.warn("Messenger/Instagram: no se pudo bajar el audio: {}", ex.getMessage());
            return null;
        }
    }

    private Audio audio(byte[] bytes, String contentType) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_AUDIO_BYTES) {
            return null;
        }
        String type = contentType == null ? "audio/ogg" : contentType.toLowerCase(Locale.ROOT).split(";")[0].trim();
        if (!type.startsWith("audio/")) {
            return null;
        }
        String url = null;
        try {
            url = s3.uploadImageBytes(bytes, type, audioExtension(type)).getUrl();
        } catch (Exception ex) {
            // Sin S3 el asesor no lo puede oír, pero todavía se puede transcribir.
            log.warn("WhatsApp: no se pudo guardar el audio: {}", ex.getMessage());
        }
        return new Audio(url, bytes, type);
    }

    /** Baja un archivo de WhatsApp por su id de media (el enlace de Meta vence en minutos). */
    private Fetched fetchWhatsApp(String mediaId, String defaultMime) throws Exception {
        if (mediaId == null || mediaId.isBlank()) {
            return null;
        }
        String token = settings.get(WaSettingsService.ACCESS_TOKEN);
        if (token == null || token.isBlank()) {
            return null;
        }
        String meta = http.get().uri(GRAPH + settings.get(WaSettingsService.GRAPH_VERSION).trim() + "/" + mediaId.trim())
                .header("Authorization", "Bearer " + token.trim()).retrieve().body(String.class);
        JsonNode json = objectMapper.readTree(meta == null ? "{}" : meta);
        String url = json.path("url").asText("");
        if (url.isBlank()) {
            return null;
        }
        byte[] bytes = http.get().uri(URI.create(url)).header("Authorization", "Bearer " + token.trim())
                .retrieve().body(byte[].class);
        return new Fetched(bytes, json.path("mime_type").asText(defaultMime));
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

    /** Extensión con la que se guarda y se manda a transcribir una nota de voz. */
    static String audioExtension(String type) {
        return switch (type == null ? "" : type) {
            case "audio/mpeg", "audio/mp3" -> ".mp3";
            case "audio/mp4", "audio/aac", "audio/m4a", "audio/x-m4a" -> ".m4a";
            case "audio/wav", "audio/x-wav" -> ".wav";
            case "audio/webm" -> ".webm";
            case "audio/amr" -> ".amr";
            default -> ".ogg";
        };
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
