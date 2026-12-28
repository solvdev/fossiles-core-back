package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.util.List;
import java.util.Locale;

/**
 * Notas de voz del cliente: se transcriben con OpenAI y el bot las contesta como si el cliente las hubiera escrito.
 * Claude no recibe audio, así que la transcripción siempre va por OpenAI: con la llave del bot si el bot usa OpenAI,
 * o con la llave aparte de {@link WaSettingsService#AI_AUDIO_API_KEY}.
 */
@Slf4j
@Service
public class WaAudioService {

    /** Con esta marca empieza el texto de un audio transcrito, en la conversación y en lo que lee la IA. */
    public static final String HEARD_MARK = "[Audio del cliente]";
    /** Del más preciso al más básico: si la cuenta no tiene uno, se intenta con el siguiente. */
    static final List<String> MODELS = List.of("gpt-4o-transcribe", "gpt-4o-mini-transcribe", "whisper-1");
    /** Transcripciones más largas se cortan: una nota de voz de venta no necesita más. */
    private static final int MAX_CHARS = 1500;
    private static final String PURPOSE = "AUDIO";

    private final WaSettingsService settings;
    private final WaAiUsageService usage;
    private final WaBotTools tools;
    private final ObjectMapper objectMapper;
    private final RestClient http;

    public WaAudioService(WaSettingsService settings, WaAiUsageService usage, WaBotTools tools, ObjectMapper objectMapper) {
        this.settings = settings;
        this.usage = usage;
        this.tools = tools;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(8_000);
        // El webhook de Meta espera la respuesta: una nota de voz normal se transcribe en pocos segundos.
        factory.setReadTimeout(25_000);
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    /**
     * Texto del mensaje para una nota de voz: «[Audio del cliente] «…»» si se pudo transcribir, o {@code fallback}
     * (el «[El cliente envió un audio]» de siempre) si está apagado, falta la llave o falló.
     */
    public String describe(WaMediaService.Audio audio, String fallback) {
        String heard = audio == null ? null : transcribe(audio.bytes(), audio.mime());
        return heard == null ? fallback : HEARD_MARK + " «" + heard + "»";
    }

    /** Transcripción en español, o null si no se pudo (apagado, sin llave, formato que OpenAI no acepta, error). */
    public String transcribe(byte[] bytes, String mime) {
        if (bytes == null || bytes.length == 0 || !settings.getBool(WaSettingsService.AI_AUDIO_ENABLED)) {
            return null;
        }
        String provider = settings.get(WaSettingsService.AI_PROVIDER).trim().toUpperCase(Locale.ROOT);
        String key = settings.get(WaSettingsService.AI_AUDIO_API_KEY).trim();
        if (key.isEmpty() && "OPENAI".equals(provider)) {
            key = settings.get(WaSettingsService.AI_API_KEY).trim();
        }
        if (key.isEmpty()) {
            log.warn("Audio: falta la llave de OpenAI para transcribir (Configuración > Asistente con IA).");
            return null;
        }
        // Con las palabras de la tienda a la vista, la transcripción no inventa parecidas («vígpera» por «billetera»).
        String hint = "Nota de voz de un cliente de Fossiles, tienda guatemalteca de artículos de cuero. Palabras que suele "
                + "decir: " + tools.vocabulary() + ".";
        for (String model : MODELS) {
            try {
                return clean(call(key, model, bytes, mime, hint));
            } catch (RestClientResponseException ex) {
                int status = ex.getStatusCode().value();
                if (status != 400 && status != 403 && status != 404) {
                    log.warn("Audio: OpenAI {} al transcribir: {}", status, ex.getResponseBodyAsString());
                    return null;
                }
                // La cuenta no tiene este modelo (o no acepta el formato): se intenta con el siguiente.
                log.warn("Audio: {} no pudo transcribir ({}): {}", model, status, ex.getResponseBodyAsString());
            } catch (Exception ex) {
                log.warn("Audio: no se pudo transcribir: {}", ex.getMessage());
                return null;
            }
        }
        return null;
    }

    private String call(String key, String model, byte[] bytes, String mime, String hint) throws Exception {
        String name = "audio" + WaMediaService.audioExtension(mime);
        HttpHeaders fileHeaders = new HttpHeaders();
        fileHeaders.setContentType(MediaType.parseMediaType(mime == null || mime.isBlank() ? "audio/ogg" : mime));
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("file", new HttpEntity<>(new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return name;
            }
        }, fileHeaders));
        form.add("model", model);
        form.add("language", "es");
        form.add("prompt", hint);
        form.add("response_format", "json");
        String response = http.post().uri(AiChatClient.OPENAI_BASE + "/audio/transcriptions")
                .header("Authorization", "Bearer " + key)
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(form)
                .retrieve()
                .body(String.class);
        JsonNode json = objectMapper.readTree(response == null ? "{}" : response);
        JsonNode tokens = json.path("usage");
        // El costo queda junto al del bot (se calcula con los precios por millón de tokens configurados).
        usage.record(PURPOSE, null, new AiChatClient.AiResult(true, null, null, "OPENAI", model,
                tokens.path("input_tokens").asInt(0), tokens.path("output_tokens").asInt(0), 1));
        return json.path("text").asText("");
    }

    private static String clean(String text) {
        String t = text == null ? "" : text.replaceAll("\\s+", " ").replace("«", "\"").replace("»", "\"").trim();
        if (t.isEmpty()) {
            return null;
        }
        return t.length() > MAX_CHARS ? t.substring(0, MAX_CHARS) + "…" : t;
    }
}
