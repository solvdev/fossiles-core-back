package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
 * <p>Con herramientas ({@link ToolDef}) la IA consulta el sistema por su cuenta: el cliente ejecuta cada llamada con el
 * {@link ToolRunner} y le devuelve el resultado, hasta que la IA responde con texto o se alcanzan {@link #MAX_TOOL_ROUNDS}.</p>
 */
@Slf4j
@Component
public class AiChatClient {

    static final String OPENAI_BASE = "https://api.openai.com/v1";
    static final String ANTHROPIC_BASE = "https://api.anthropic.com";
    /** gpt-4o-mini se apaga el 2027-01-14 (aviso de OpenAI); el mini vigente es gpt-5.4-mini. */
    static final String DEFAULT_OPENAI_MODEL = "gpt-5.4-mini";
    static final String DEFAULT_CLAUDE_MODEL = "claude-opus-5-5";
    /** Vueltas de herramientas por respuesta: suficiente para buscar, ver detalle y mandar fotos. */
    static final int MAX_TOOL_ROUNDS = 6;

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

    /** role: "user" o "assistant". images = enlaces públicos de las fotos que van con el mensaje (solo del cliente). */
    public record AiMessage(String role, String content, List<String> images) {
        public AiMessage(String role, String content) {
            this(role, content, List.of());
        }

        public AiMessage {
            images = images == null ? List.of() : List.copyOf(images);
        }
    }

    /** inputTokens / outputTokens suman todas las vueltas de herramientas de esta respuesta. */
    public record AiResult(boolean ok, String text, String error, String provider, String model,
                           int inputTokens, int outputTokens, int rounds) {
        public AiResult(boolean ok, String text, String error, String provider, String model) {
            this(ok, text, error, provider, model, 0, 0, 0);
        }

        AiResult withUsage(Usage u) {
            return new AiResult(ok, text, error, provider, model, u.input, u.output, u.rounds);
        }
    }

    /** Tokens que se van juntando en las vueltas de una misma respuesta. */
    static final class Usage {
        int input;
        int output;
        int rounds;

        void addOpenAi(JsonNode usage) {
            rounds++;
            input += usage.path("prompt_tokens").asInt(0);
            output += usage.path("completion_tokens").asInt(0);
        }

        void addAnthropic(JsonNode usage) {
            rounds++;
            input += usage.path("input_tokens").asInt(0) + usage.path("cache_creation_input_tokens").asInt(0)
                    + usage.path("cache_read_input_tokens").asInt(0);
            output += usage.path("output_tokens").asInt(0);
        }
    }

    /** Herramienta que la IA puede llamar. parameters es un JSON Schema de tipo object. */
    public record ToolDef(String name, String description, Map<String, Object> parameters) {
    }

    /** Ejecuta una herramienta y devuelve el resultado en texto para la IA. */
    @FunctionalInterface
    public interface ToolRunner {
        String run(String name, JsonNode arguments);
    }

    public AiResult chat(String systemPrompt, List<AiMessage> history) {
        return chat(systemPrompt, history, List.of(), null);
    }

    public AiResult chat(String systemPrompt, List<AiMessage> history, List<ToolDef> tools, ToolRunner runner) {
        List<ToolDef> toolList = tools == null || runner == null ? List.of() : tools;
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
            return call(provider, apiKey, model, baseUrl, systemPrompt, messages, toolList, runner, false);
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().value() == 400 && messages.stream().anyMatch(m -> !m.images().isEmpty())) {
                // El modelo no acepta imágenes o no pudo bajar la foto: se contesta sin verla en vez de dejar al cliente
                // sin respuesta.
                log.warn("IA: {} rechazó la foto del cliente ({}); se contesta sin ella", provider,
                        errorMessage(ex.getResponseBodyAsString()));
                List<AiMessage> plain = messages.stream().map(m -> new AiMessage(m.role(), m.content())).toList();
                try {
                    return call(provider, apiKey, model, baseUrl, systemPrompt, plain, toolList, runner, false);
                } catch (RestClientResponseException again) {
                    return new AiResult(false, null, "IA " + again.getStatusCode().value() + ": "
                            + errorMessage(again.getResponseBodyAsString()), provider, model);
                } catch (Exception again) {
                    return new AiResult(false, null, "Error de conexión con la IA: " + again.getMessage(), provider, model);
                }
            }
            return new AiResult(false, null, "IA " + ex.getStatusCode().value() + ": " + errorMessage(ex.getResponseBodyAsString()),
                    provider, model);
        } catch (Exception ex) {
            log.warn("IA: error llamando a {}: {}", provider, ex.getMessage());
            return new AiResult(false, null, "Error de conexión con la IA: " + ex.getMessage(), provider, model);
        }
    }

    /** lowDetail = todas las imágenes en detalle bajo (solo OpenAI lo distingue). */
    private AiResult call(String provider, String apiKey, String model, String baseUrl, String systemPrompt,
                          List<AiMessage> messages, List<ToolDef> toolList, ToolRunner runner, boolean lowDetail) throws Exception {
        if ("ANTHROPIC".equals(provider)) {
            return callAnthropic(apiKey, model.isEmpty() ? DEFAULT_CLAUDE_MODEL : model,
                    baseUrl.isEmpty() ? ANTHROPIC_BASE : stripSlash(baseUrl), systemPrompt, messages, toolList, runner);
        }
        return callOpenAi(apiKey, model.isEmpty() ? DEFAULT_OPENAI_MODEL : model,
                baseUrl.isEmpty() ? OPENAI_BASE : stripSlash(baseUrl), systemPrompt, messages, provider, toolList, runner,
                lowDetail);
    }

    /**
     * Pregunta suelta sobre varias imágenes (sin herramientas ni historial): la usa el bot para comparar la foto del
     * cliente con las del catálogo. Las imágenes van en detalle bajo: para reconocer un producto alcanza y cuesta poco.
     * La respuesta no pasa por {@link #normalize}: es un solo mensaje.
     */
    public AiResult look(String systemPrompt, String question, List<String> imageUrls) {
        String provider = settings.get(WaSettingsService.AI_PROVIDER).trim().toUpperCase(Locale.ROOT);
        String apiKey = settings.get(WaSettingsService.AI_API_KEY).trim();
        String model = settings.get(WaSettingsService.AI_MODEL).trim();
        String baseUrl = settings.get(WaSettingsService.AI_BASE_URL).trim();
        if (apiKey.isEmpty()) {
            return new AiResult(false, null, "Falta el API token de IA (Configuración > Chatbot).", provider, model);
        }
        try {
            return call(provider, apiKey, model, baseUrl, systemPrompt,
                    List.of(new AiMessage("user", question, imageUrls)), List.of(), null, true);
        } catch (RestClientResponseException ex) {
            return new AiResult(false, null, "IA " + ex.getStatusCode().value() + ": " + errorMessage(ex.getResponseBodyAsString()),
                    provider, model);
        } catch (Exception ex) {
            log.warn("IA: error comparando fotos con {}: {}", provider, ex.getMessage());
            return new AiResult(false, null, "Error de conexión con la IA: " + ex.getMessage(), provider, model);
        }
    }

    /** Contenido de un mensaje para OpenAI: texto solo, o texto + imágenes. */
    private void putOpenAiContent(ObjectNode node, AiMessage m, boolean low) {
        if (m.images().isEmpty() || !"user".equals(m.role())) {
            node.put("content", m.content());
            return;
        }
        ArrayNode parts = node.putArray("content");
        parts.addObject().put("type", "text").put("text", m.content());
        for (String url : m.images()) {
            // La foto del mensaje que se está contestando va con detalle automático (se leen textos y capturas); las
            // de mensajes anteriores solo dan contexto y van en detalle bajo para no gastar de más.
            parts.addObject().put("type", "image_url").putObject("image_url").put("url", url)
                    .put("detail", low ? "low" : "auto");
        }
    }

    /** Contenido de un mensaje para Claude: texto solo, o imágenes + texto. */
    private void putAnthropicContent(ObjectNode node, AiMessage m) {
        if (m.images().isEmpty() || !"user".equals(m.role())) {
            node.put("content", m.content());
            return;
        }
        ArrayNode parts = node.putArray("content");
        for (String url : m.images()) {
            parts.addObject().put("type", "image").putObject("source").put("type", "url").put("url", url);
        }
        parts.addObject().put("type", "text").put("text", m.content());
    }

    private AiResult callOpenAi(String apiKey, String model, String baseUrl, String system, List<AiMessage> messages,
                                String provider, List<ToolDef> tools, ToolRunner runner, boolean lowDetail) throws Exception {
        ArrayNode payloadMessages = objectMapper.createArrayNode();
        if (system != null && !system.isBlank()) {
            payloadMessages.addObject().put("role", "system").put("content", system);
        }
        for (int i = 0; i < messages.size(); i++) {
            AiMessage m = messages.get(i);
            putOpenAiContent(payloadMessages.addObject().put("role", m.role()), m, lowDetail || i < messages.size() - 1);
        }
        ArrayNode toolsJson = objectMapper.createArrayNode();
        for (ToolDef t : tools) {
            ObjectNode fn = toolsJson.addObject().put("type", "function").putObject("function");
            fn.put("name", t.name()).put("description", t.description());
            fn.set("parameters", objectMapper.valueToTree(t.parameters()));
        }
        Usage usage = new Usage();
        for (int round = 0; round <= MAX_TOOL_ROUNDS; round++) {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("model", model);
            if (acceptsTemperature(model)) {
                // Más bajo = respuestas parejas y menos inventadas; un bot de ventas no necesita creatividad.
                body.put("temperature", 0.3);
            }
            body.set("messages", payloadMessages);
            // En la última vuelta ya no se ofrecen herramientas: la IA tiene que contestar con lo que juntó.
            if (!toolsJson.isEmpty() && round < MAX_TOOL_ROUNDS) {
                body.set("tools", toolsJson);
            }
            String response = http.post()
                    .uri(baseUrl + "/chat/completions")
                    .header("Authorization", "Bearer " + apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(objectMapper.writeValueAsString(body))
                    .retrieve()
                    .body(String.class);
            JsonNode parsed = objectMapper.readTree(response == null ? "{}" : response);
            usage.addOpenAi(parsed.path("usage"));
            JsonNode message = parsed.path("choices").path(0).path("message");
            JsonNode calls = message.path("tool_calls");
            if (calls.isArray() && !calls.isEmpty() && runner != null) {
                payloadMessages.add(message);
                for (JsonNode call : calls) {
                    String name = call.path("function").path("name").asText("");
                    JsonNode args = parseArgs(call.path("function").path("arguments").asText("{}"));
                    payloadMessages.addObject().put("role", "tool").put("tool_call_id", call.path("id").asText(""))
                            .put("content", runTool(runner, name, args));
                }
                continue;
            }
            String text = message.path("content").asText("");
            if (text.isBlank()) {
                return new AiResult(false, null, "La IA no devolvió texto.", provider, model).withUsage(usage);
            }
            return new AiResult(true, text.trim(), null, provider, model).withUsage(usage);
        }
        return new AiResult(false, null, "La IA no terminó de responder (demasiadas consultas).", provider, model).withUsage(usage);
    }

    private AiResult callAnthropic(String apiKey, String model, String baseUrl, String system, List<AiMessage> messages,
                                   List<ToolDef> tools, ToolRunner runner) throws Exception {
        ArrayNode payloadMessages = objectMapper.createArrayNode();
        for (AiMessage m : messages) {
            putAnthropicContent(payloadMessages.addObject().put("role", m.role()), m);
        }
        ArrayNode toolsJson = objectMapper.createArrayNode();
        for (ToolDef t : tools) {
            ObjectNode tool = toolsJson.addObject().put("name", t.name()).put("description", t.description());
            tool.set("input_schema", objectMapper.valueToTree(t.parameters()));
        }
        boolean currentGen = supportsEffortAndFallbacks(model);
        Usage usage = new Usage();
        for (int round = 0; round <= MAX_TOOL_ROUNDS; round++) {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("model", model);
            body.put("max_tokens", 4000);
            if (system != null && !system.isBlank()) {
                body.put("system", system);
            }
            body.set("messages", payloadMessages);
            if (!toolsJson.isEmpty()) {
                body.set("tools", toolsJson);
                if (round >= MAX_TOOL_ROUNDS) {
                    // Última vuelta: tiene que contestar con lo que ya juntó.
                    body.putObject("tool_choice").put("type", "none");
                }
            }
            if (currentGen) {
                // Chat corto: esfuerzo bajo es suficiente y responde más rápido.
                body.putObject("output_config").put("effort", "low");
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
            String response = request.body(objectMapper.writeValueAsString(body)).retrieve().body(String.class);
            JsonNode json = objectMapper.readTree(response == null ? "{}" : response);
            usage.addAnthropic(json.path("usage"));
            String stop = json.path("stop_reason").asText();
            if ("refusal".equals(stop)) {
                return new AiResult(false, null, "La IA rechazó responder este mensaje.", "ANTHROPIC", model).withUsage(usage);
            }
            if ("tool_use".equals(stop) && runner != null) {
                // El turno del asistente se devuelve tal cual (con sus bloques tool_use) y luego los resultados.
                payloadMessages.addObject().put("role", "assistant").set("content", json.path("content"));
                ArrayNode results = payloadMessages.addObject().put("role", "user").putArray("content");
                for (JsonNode block : json.path("content")) {
                    if ("tool_use".equals(block.path("type").asText())) {
                        results.addObject().put("type", "tool_result").put("tool_use_id", block.path("id").asText())
                                .put("content", runTool(runner, block.path("name").asText(), block.path("input")));
                    }
                }
                continue;
            }
            StringBuilder text = new StringBuilder();
            for (JsonNode block : json.path("content")) {
                if ("text".equals(block.path("type").asText())) {
                    text.append(block.path("text").asText(""));
                }
            }
            if (text.toString().isBlank()) {
                return new AiResult(false, null, "La IA no devolvió texto.", "ANTHROPIC", model).withUsage(usage);
            }
            return new AiResult(true, text.toString().trim(), null, "ANTHROPIC", model).withUsage(usage);
        }
        return new AiResult(false, null, "La IA no terminó de responder (demasiadas consultas).", "ANTHROPIC", model).withUsage(usage);
    }

    private String runTool(ToolRunner runner, String name, JsonNode args) {
        try {
            String out = runner.run(name, args == null ? objectMapper.createObjectNode() : args);
            return out == null || out.isBlank() ? "Sin resultados." : out;
        } catch (Exception ex) {
            log.warn("IA: la herramienta {} falló: {}", name, ex.getMessage());
            return "Error consultando el sistema: " + ex.getMessage();
        }
    }

    private JsonNode parseArgs(String raw) {
        try {
            JsonNode n = objectMapper.readTree(raw == null || raw.isBlank() ? "{}" : raw);
            return n.isObject() ? n : objectMapper.createObjectNode();
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }

    /** effort y fallbacks existen en la generación 5 de Claude; en modelos viejos darían 400. */
    /** Los modelos de razonamiento de OpenAI (o1, o3, o4, gpt-5…) rechazan temperature distinto de 1. */
    private static boolean acceptsTemperature(String model) {
        String m = model == null ? "" : model.toLowerCase(Locale.ROOT);
        return !(m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4") || m.startsWith("gpt-5")
                || m.startsWith("gpt-6"));
    }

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
                List<String> images = new ArrayList<>(last.images());
                images.addAll(m.images());
                out.add(new AiMessage(role, last.content() + "\n" + m.content(), images));
            } else {
                out.add(new AiMessage(role, m.content(), m.images()));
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
