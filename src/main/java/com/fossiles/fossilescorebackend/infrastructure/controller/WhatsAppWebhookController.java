package com.fossiles.fossilescorebackend.infrastructure.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaBotTools;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaChatbotService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaMediaService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaDemoInvoiceService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaPublicPageService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaSettingsService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaSocialInboundService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaStore;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WhatsAppCloudClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Rutas públicas (sin JWT, /api/public/**):
 * <ul>
 *   <li>Webhook de Meta: verificación (GET) y mensajes/estados (POST, firmado con X-Hub-Signature-256).</li>
 *   <li>Página de factura + garantía que se manda por WhatsApp (token aleatorio, no adivinable).</li>
 *   <li>Factura de ejemplo del kiosco de prueba (UUID DEMO-… aleatorio; nunca pasó por la SAT).</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/public/whatsapp")
@RequiredArgsConstructor
public class WhatsAppWebhookController {

    private final WaSettingsService settings;
    private final WhatsAppCloudClient client;
    private final WaChatbotService chatbot;
    private final WaStore store;
    private final WaPublicPageService publicPage;
    private final WaDemoInvoiceService demoInvoice;
    private final ObjectMapper objectMapper;
    private final WaBotTools botTools;
    private final WaSocialInboundService socialInbound;
    private final WaMediaService media;

    /**
     * Solo en pruebas: a dónde mandar una garantía que no está en esta base. La plantilla «factura_garantia» salió en
     * producción con el botón apuntando a coretest; así esos botones ya enviados abren la factura. Vacío en producción.
     */
    @Value("${WA_WARRANTY_FALLBACK_URL:}")
    private String warrantyFallbackUrl;

    @GetMapping("/webhook")
    public ResponseEntity<String> verify(
            @RequestParam(name = "hub.mode", required = false) String mode,
            @RequestParam(name = "hub.verify_token", required = false) String token,
            @RequestParam(name = "hub.challenge", required = false) String challenge) {
        String expected = settings.get(WaSettingsService.VERIFY_TOKEN);
        if ("subscribe".equals(mode) && expected != null && !expected.isBlank() && expected.equals(token)) {
            return ResponseEntity.ok(challenge);
        }
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body("verify token inválido");
    }

    @PostMapping("/webhook")
    public ResponseEntity<String> receive(
            @RequestBody String rawBody,
            @RequestHeader(name = "X-Hub-Signature-256", required = false) String signature) {
        if (!settings.tablesReady()) {
            return ResponseEntity.ok("ignored");
        }
        if (!client.validSignature(rawBody, signature)) {
            log.warn("WhatsApp webhook: firma inválida o falta el App Secret en Configuración");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("bad signature");
        }
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            if (WaSocialInboundService.handles(root)) {
                // Facebook Messenger («page») e Instagram («instagram»): misma app, misma URL y misma firma.
                socialInbound.handle(root);
                return ResponseEntity.ok("ok");
            }
            for (JsonNode entry : root.path("entry")) {
                for (JsonNode change : entry.path("changes")) {
                    if (change.has("value")) {
                        handleValue(change.path("value"));
                    }
                }
            }
        } catch (Exception ex) {
            // Siempre 200: si Meta recibe error, reintenta y desactiva el webhook tras muchos fallos.
            log.warn("WhatsApp webhook: no se pudo procesar: {}", ex.getMessage());
        }
        return ResponseEntity.ok("ok");
    }

    private void handleValue(JsonNode value) {
        String phoneNumberId = value.path("metadata").path("phone_number_id").asText(null);
        String profileName = value.path("contacts").path(0).path("profile").path("name").asText(null);
        for (JsonNode msg : value.path("messages")) {
            String text = messageText(msg, "El cliente envió");
            // Escribió desde una tarjeta del catálogo de WhatsApp («Enviar mensaje» sobre un producto).
            String referred = msg.path("context").path("referred_product").path("product_retailer_id").asText("");
            if (!referred.isBlank()) {
                text = "[Pregunta por el producto del catálogo " + botTools.productLabel(referred) + " (código " + referred
                        + ")] " + text;
            }
            String id = msg.path("id").asText(null);
            // La foto se guarda antes (el enlace de Meta vence en minutos); si Meta reintenta el webhook no se baja otra vez.
            String photo = "image".equals(msg.path("type").asText("")) && !(id != null && store.inboundExists(id))
                    ? media.saveWhatsAppImage(msg.path("image").path("id").asText(null)) : null;
            chatbot.handleInbound(phoneNumberId, msg.path("from").asText(), profileName, text, id, photo);
        }
        // Coexistencia (campo smb_message_echoes): lo que una asesora mandó desde la app de WhatsApp Business. Se guarda en
        // la conversación y el bot se calla en ese chat un rato para no contestar encima de ella.
        for (JsonNode echo : value.path("message_echoes")) {
            String id = echo.path("id").asText(null);
            String photo = "image".equals(echo.path("type").asText("")) && !(id != null && store.outboundExists(id))
                    ? media.saveWhatsAppImage(echo.path("image").path("id").asText(null)) : null;
            chatbot.handleAdvisorEcho(phoneNumberId, echo.path("to").asText(), messageText(echo, "El asesor envió"), id, photo);
        }
        for (JsonNode status : value.path("statuses")) {
            String error = status.path("errors").path(0).path("title").asText(null);
            String detail = status.path("errors").path(0).path("error_data").path("details").asText(null);
            // El código de Meta va al final: con él se reconoce el motivo (131026 no entregable, 130472 experimento…).
            int code = status.path("errors").path(0).path("code").asInt(0);
            String full = detail != null ? error + " — " + detail : error;
            store.updateStatusByMetaId(status.path("id").asText(), status.path("status").asText(),
                    full != null && code > 0 ? full + " (código " + code + ")" : full);
        }
    }

    @GetMapping(value = "/garantia/{token}", produces = MediaType.TEXT_HTML_VALUE + ";charset=UTF-8")
    public ResponseEntity<String> warranty(@PathVariable String token) {
        String html = publicPage.warrantyHtml(token);
        if (html == null) {
            if (!warrantyFallbackUrl.isBlank() && token.matches("[a-f0-9]{16,64}")) {
                return ResponseEntity.status(HttpStatus.FOUND)
                        .location(java.net.URI.create(warrantyFallbackUrl.trim() + "/api/public/whatsapp/garantia/" + token))
                        .build();
            }
            return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.TEXT_HTML)
                    .body("<html><body style=\"font-family:sans-serif;padding:40px\">Enlace no válido.</body></html>");
        }
        return ResponseEntity.ok().contentType(new MediaType("text", "html", java.nio.charset.StandardCharsets.UTF_8)).body(html);
    }

    @GetMapping(value = "/factura-prueba/{uuid}", produces = MediaType.TEXT_HTML_VALUE + ";charset=UTF-8")
    public ResponseEntity<String> demoInvoice(@PathVariable String uuid) {
        String html = demoInvoice.html(uuid);
        if (html == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).contentType(MediaType.TEXT_HTML)
                    .body("<html><body style=\"font-family:sans-serif;padding:40px\">Factura no encontrada.</body></html>");
        }
        return ResponseEntity.ok().contentType(new MediaType("text", "html", java.nio.charset.StandardCharsets.UTF_8)).body(html);
    }

    /** Texto legible de un mensaje (del cliente o eco de la asesora); lo que no es texto va entre corchetes. */
    private String messageText(JsonNode msg, String sentBy) {
        String type = msg.path("type").asText("");
        return switch (type) {
            case "text" -> msg.path("text").path("body").asText("");
            case "button" -> msg.path("button").path("text").asText("");
            case "interactive" -> interactiveText(msg.path("interactive"));
            case "order" -> orderText(msg.path("order"));
            case "image", "video", "document", "audio", "sticker" ->
                    "[" + sentBy + " " + mediaLabel(type) + "]" + (msg.path(type).path("caption").isMissingNode() ? ""
                            : " " + msg.path(type).path("caption").asText(""));
            case "location" -> "[Ubicación] " + msg.path("location").path("latitude").asText() + ","
                    + msg.path("location").path("longitude").asText();
            default -> "[" + type + "]";
        };
    }

    private static String mediaLabel(String type) {
        return switch (type) {
            case "image" -> "una foto";
            case "video" -> "un video";
            case "document" -> "un archivo";
            case "audio" -> "un audio";
            case "sticker" -> "un sticker";
            default -> type;
        };
    }

    /** Carrito enviado desde el catálogo de WhatsApp: «Quiero pedir esto del catálogo: 1 × Billetera Aldo (código B-14) a Q 355.00». */
    private String orderText(JsonNode order) {
        java.util.List<String> lines = new java.util.ArrayList<>();
        for (JsonNode item : order.path("product_items")) {
            String code = item.path("product_retailer_id").asText("");
            String price = "";
            try {
                price = item.path("item_price").isMissingNode() ? ""
                        : " a Q " + new java.math.BigDecimal(item.path("item_price").asText("0")).setScale(2, java.math.RoundingMode.HALF_UP);
            } catch (NumberFormatException ignored) {
                // precio raro: se omite
            }
            lines.add(item.path("quantity").asInt(1) + " × " + botTools.productLabel(code) + " (código " + code + ")" + price);
        }
        String note = order.path("text").asText("");
        return "Quiero pedir esto del catálogo: " + String.join(", ", lines) + (note.isBlank() ? "" : ". " + note);
    }

    /**
     * Respuesta a un botón o a la lista de catálogo. Las opciones del catálogo traen en su id qué eligió el cliente
     * (PROD:nombre o CAT:categoría): se convierte en una frase clara para el bot.
     */
    static String interactiveText(JsonNode interactive) {
        JsonNode list = interactive.path("list_reply");
        if (!list.isMissingNode()) {
            String id = list.path("id").asText("");
            String title = list.path("title").asText("");
            if (id.startsWith("PROD:")) {
                return "Quiero ver «" + id.substring(5) + "» (lo elegí del catálogo)";
            }
            if (id.startsWith("CAT:")) {
                return "Quiero ver el catálogo de " + id.substring(4).toLowerCase(java.util.Locale.ROOT);
            }
            return title;
        }
        return interactive.path("button_reply").path("title").asText("");
    }
}
