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
import java.util.Locale;
import java.util.Map;

/**
 * Cliente de IA agnóstico al proveedor, por HTTP directo (sin SDK) para que el mismo módulo sirva con:
 * <ul>
 *   <li>OPENAI: {@code /v1/chat/completions}. Acepta modelos afinados ({@code ft:gpt-...}).</li>
 *   <li>OPENAI_COMPATIBLE: cualquier API con el mismo formato (base URL configurable).</li>
 *   <li>ANTHROPIC: Claude, {@code /v1/messages}.</li>
 * </ul>
 * Proveedor, llave, modelo y URL salen de {@link WaSettingsService}.
 */
@Slf4j
@Component
public class AiChatClient {

    static final String OPENAI_BASE = "https://api.openai.com/v1";
    static final String ANTHROPIC_BASE = "https://api.anthropic.com";
    static final String DEFAULT_OPENAI_MODEL = "gpt-4o-mini";
    static final String DEFAULT_CLAUDE_MODEL = "claude-opus-5-5";

    private final WaSettingsService settings;
    private final ObjectMapper objectMapper;
    private final RestClient http;

    public AiChatClient(WaSettingsService settings, ObjectMapper objectMapper) {
        this.settings = settings;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(10_000);
        factory.setReadTimeout(90_000);
        this.http = RestClient.builder().requestFactory(factory).build();
    }

    /** role: "user" o "assistant". */
    public record AiMessage(String role, String content) {
    }

    public record AiResult(boolean ok, String text, String error, String provider, String model) {
    }

    public AiResult chat(String systemPrompt, List<AiMessage> history) {
        String provider = settings.get(WaSettingsService.AI_PROVIDER).trim().toUpperCase(Locale.ROOT);
        String apiKey = settings.get(WaSettingsService.AI_API_KEY).trim();
        String model = settings.get(WaSettingsService.AI_MODEL).trim();
        String baseUrl = settings.get(WaSettingsService.AI_BASE_URL).trim();
        if (apiKey.isEmpty()) {
            return new AiResult(false, null, "Falta el API token de IA (Configuración > Chatbot).", provider, model);
        }
        List<AiMessage> messages = normalize(history);
        if (messages.isEmpty()) {
            return new AiResult(false, null, "No hay mensaje del cliente para responder.", provider, model);
        }
        try {
            if ("ANTHROPIC".equals(provider)) {
                return callAnthropic(apiKey, model.isEmpty() ? DEFAULT_CLAUDE_MODEL : model,
                        baseUrl.isEmpty() ? ANTHROPIC_BASE : stripSlash(baseUrl), systemPrompt, messages);
            }
            return callOpenAi(apiKey, model.isEmpty() ? DEFAULT_OPENAI_MODEL : model,
                    baseUrl.isEmpty() ? OPENAI_BASE : stripSlash(baseUrl), systemPrompt, messages, provider);
        } catch (RestClientResponseException ex) {
            return new AiResult(false, null, "IA " + ex.getStatusCode().value() + ": " + errorMessage(ex.getResponseBodyAsString()),
                    provider, model);
        } catch (Exception ex) {
            log.warn("IA: error llamando a {}: {}", provider, ex.getMessage());
            return new AiResult(false, null, "Error de conexión con la IA: " + ex.getMessage(), provider, model);
        }
    }

    private AiResult callOpenAi(String apiKey, String model, String baseUrl, String system, List<AiMessage> messages,
                                String provider) throws Exception {
        List<Map<String, Object>> payloadMessages = new ArrayList<>();
        if (system != null && !system.isBlank()) {
            payloadMessages.add(Map.of("role", "system", "content", system));
        }
        for (AiMessage m : messages) {
            payloadMessages.add(Map.of("role", m.role(), "content", m.content()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", payloadMessages);
        String response = http.post()
                .uri(baseUrl + "/chat/completions")
                .header("Authorization", "Bearer " + apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(String.class);
        JsonNode json = objectMapper.readTree(response == null ? "{}" : response);
        String text = json.path("choices").path(0).path("message").path("content").asText("");
        if (text.isBlank()) {
            return new AiResult(false, null, "La IA no devolvió texto.", provider, model);
        }
        return new AiResult(true, text.trim(), null, provider, model);
    }

    private AiResult callAnthropic(String apiKey, String model, String baseUrl, String system, List<AiMessage> messages)
            throws Exception {
        List<Map<String, Object>> payloadMessages = new ArrayList<>();
        for (AiMessage m : messages) {
            payloadMessages.add(Map.of("role", m.role(), "content", m.content()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("max_tokens", 4000);
        if (system != null && !system.isBlank()) {
            body.put("system", system);
        }
        body.put("messages", payloadMessages);
        boolean currentGen = supportsEffortAndFallbacks(model);
        if (currentGen) {
            // Chat corto: esfuerzo bajo es suficiente y responde más rápido.
            body.put("output_config", Map.of("effort", "low"));
            // Si el filtro de seguridad rechaza, el servidor reintenta con otro modelo en vez de dejar al cliente sin respuesta.
            body.put("fallbacks", "default");
        }
        RestClient.RequestBodySpec request = http.post()
                .uri(baseUrl + "/v1/messages")
                .header("x-api-key", apiKey)
                .header("anthropic-version", "2023-06-01")
                .contentType(MediaType.APPLICATION_JSON);
        if (currentGen) {
            request = request.header("anthropic-beta", "server-side-fallback-2026-07-01");
        }
        String response = request.body(body).retrieve().body(String.class);
        JsonNode json = objectMapper.readTree(response == null ? "{}" : response);
        if ("refusal".equals(json.path("stop_reason").asText())) {
            return new AiResult(false, null, "La IA rechazó responder este mensaje.", "ANTHROPIC", model);
        }
        StringBuilder text = new StringBuilder();
        for (JsonNode block : json.path("content")) {
            if ("text".equals(block.path("type").asText())) {
                text.append(block.path("text").asText(""));
            }
        }
        if (text.toString().isBlank()) {
            return new AiResult(false, null, "La IA no devolvió texto.", "ANTHROPIC", model);
        }
        return new AiResult(true, text.toString().trim(), null, "ANTHROPIC", model);
    }

    /** effort y fallbacks existen en la generación 5 de Claude; en modelos viejos darían 400. */
    private static boolean supportsEffortAndFallbacks(String model) {
        String m = model.toLowerCase(Locale.ROOT);
        return m.startsWith("claude-opus-5") || m.startsWith("claude-sonnet-5") || m.startsWith("claude-fable-5");
    }

    /** El historial debe empezar con «user» y alternar; se juntan mensajes seguidos del mismo rol. */
    static List<AiMessage> normalize(List<AiMessage> history) {
        List<AiMessage> out = new ArrayList<>();
        if (history == null) {
            return out;
        }
        for (AiMessage m : history) {
            if (m == null || m.content() == null || m.content().isBlank()) {
                continue;
            }
            String role = "assistant".equals(m.role()) ? "assistant" : "user";
            if (out.isEmpty() && "assistant".equals(role)) {
                continue;
            }
            if (!out.isEmpty() && out.get(out.size() - 1).role().equals(role)) {
                AiMessage last = out.remove(out.size() - 1);
                out.add(new AiMessage(role, last.content() + "\n" + m.content()));
            } else {
                out.add(new AiMessage(role, m.content()));
            }
        }
        while (!out.isEmpty() && "assistant".equals(out.get(out.size() - 1).role())) {
            out.remove(out.size() - 1);
        }
        return out;
    }

    private String errorMessage(String body) {
        try {
            JsonNode err = objectMapper.readTree(body).path("error");
            String msg = err.path("message").asText("");
            return msg.isBlank() ? body : msg;
        } catch (Exception ignored) {
            return body;
        }
    }

    private static String stripSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
