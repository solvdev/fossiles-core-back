package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Webhook de Facebook Messenger ({@code object = "page"}) e Instagram ({@code object = "instagram"}). Llega a la misma
 * URL que WhatsApp, firmado con el mismo App Secret. Formato: {@code entry[].messaging[]} con {@code sender.id},
 * {@code recipient.id} y {@code message} / {@code postback} / {@code delivery} / {@code read}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaSocialInboundService {

    /** Los ecos se miran unos segundos después: el sistema guarda lo que mandó cuando Meta le contesta. */
    private static final int ECHO_DELAY_SECONDS = 8;

    private final WaSettingsService settings;
    private final WaChatbotService chatbot;
    private final WaStore store;
    private final WaMediaService media;
    private final WaAudioService audio;

    private final ScheduledExecutorService echoes = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "wa-social-echo");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    void stop() {
        echoes.shutdownNow();
    }

    public static boolean handles(JsonNode root) {
        String object = root.path("object").asText("");
        return "page".equals(object) || "instagram".equals(object);
    }

    public void handle(JsonNode root) {
        boolean instagram = "instagram".equals(root.path("object").asText(""));
        String platform = instagram ? WaStore.CH_INSTAGRAM : WaStore.CH_MESSENGER;
        if (!settings.getBool(instagram ? WaSettingsService.INSTAGRAM_ENABLED : WaSettingsService.MESSENGER_ENABLED)) {
            return; // apagado en Configuración > Facebook e Instagram
        }
        String ownId = settings.get(instagram ? WaSettingsService.IG_ACCOUNT_ID : WaSettingsService.FB_PAGE_ID).trim();
        for (JsonNode entry : root.path("entry")) {
            String entryId = entry.path("id").asText("");
            if (!ownId.isEmpty() && !ownId.equals(entryId)) {
                log.debug("Messenger/Instagram: evento de otra cuenta ({}), se ignora", entryId);
                continue;
            }
            for (JsonNode event : entry.path("messaging")) {
                try {
                    handleEvent(platform, entryId, event);
                } catch (Exception ex) {
                    log.warn("Messenger/Instagram: no se pudo procesar un evento: {}", ex.getMessage());
                }
            }
        }
    }

    private void handleEvent(String platform, String ownId, JsonNode event) {
        String sender = event.path("sender").path("id").asText("");
        String recipient = event.path("recipient").path("id").asText("");
        JsonNode message = event.path("message");
        if (!message.isMissingNode()) {
            if (message.path("is_deleted").asBoolean(false)) {
                return;
            }
            String mid = message.path("mid").asText(null);
            if (message.path("is_echo").asBoolean(false) || (!ownId.isEmpty() && ownId.equals(sender))) {
                String appId = message.path("app_id").asText("");
                String ourApp = settings.get(WaSettingsService.META_APP_ID).trim();
                if (!ourApp.isEmpty() && ourApp.equals(appId)) {
                    return; // lo mandó este sistema por la API
                }
                String text = messageText(message, "El asesor envió");
                String echoImage = imageUrl(message);
                echoes.schedule(() -> {
                    try {
                        boolean known = mid != null && store.outboundExists(mid);
                        chatbot.handleSocialEcho(platform, recipient, text, mid, known ? null : media.saveFromUrl(echoImage));
                    } catch (Exception ex) {
                        log.warn("Messenger/Instagram: no se pudo guardar el eco: {}", ex.getMessage());
                    }
                }, ECHO_DELAY_SECONDS, TimeUnit.SECONDS);
                return;
            }
            boolean known = mid != null && store.inboundExists(mid);
            if (!known) {
                // Llegó desde un anuncio: Meta lo dice en el mensaje (o en el evento) con «referral».
                WaAdService.Referral referral = WaAdService.fromSocial(
                        message.has("referral") ? message.path("referral") : event.path("referral"));
                chatbot.handleSocialReferral(platform, sender, referral);
            }
            String text = messageText(message, "El cliente envió");
            String voiceUrl = known ? null : attachmentUrl(message, "audio");
            if (voiceUrl != null && message.path("text").asText("").isBlank()) {
                // Nota de voz: se transcribe y el bot la contesta como si el cliente la hubiera escrito.
                WaMediaService.Audio voice = media.saveAudioFromUrl(voiceUrl);
                chatbot.handleSocialInbound(platform, sender, audio.describe(voice, text), mid,
                        voice == null ? null : voice.url(), WaStore.T_AUDIO);
                return;
            }
            chatbot.handleSocialInbound(platform, sender, text, mid, known ? null : media.saveFromUrl(imageUrl(message)));
            return;
        }
        JsonNode postback = event.path("postback");
        if (postback.isMissingNode() && event.has("referral")) {
            // Cliente que ya tenía chat y volvió a entrar desde un anuncio: Meta manda solo el «referral».
            chatbot.handleSocialReferral(platform, sender, WaAdService.fromSocial(event.path("referral")));
            return;
        }
        if (!postback.isMissingNode()) {
            String title = postback.path("title").asText("");
            chatbot.handleSocialInbound(platform, sender, title.isBlank() ? postback.path("payload").asText("") : title,
                    postback.path("mid").asText(null));
            return;
        }
        for (JsonNode mid : event.path("delivery").path("mids")) {
            store.updateStatusByMetaId(mid.asText(), "delivered", null);
        }
        JsonNode read = event.path("read");
        if (!read.isMissingNode()) {
            if (read.hasNonNull("mid")) {
                store.updateStatusByMetaId(read.path("mid").asText(), "read", null); // Instagram
            } else if (read.path("watermark").asLong(0) > 0) {
                store.markReadUntil(WaSocialClient.address(platform, sender), new Timestamp(read.path("watermark").asLong()));
            }
        }
    }

    /** Enlace de la primera foto adjunta (Meta lo da directo, pero vence), o null si el mensaje no trae foto. */
    static String imageUrl(JsonNode message) {
        return attachmentUrl(message, "image");
    }

    /** Enlace del primer adjunto de ese tipo («image», «audio»), o null si no trae. */
    static String attachmentUrl(JsonNode message, String type) {
        for (JsonNode att : message.path("attachments")) {
            if (type.equals(att.path("type").asText(""))) {
                String url = att.path("payload").path("url").asText("");
                if (!url.isBlank()) {
                    return url;
                }
            }
        }
        return null;
    }

    /** Texto legible: lo que no es texto va entre corchetes, como en WhatsApp. */
    static String messageText(JsonNode message, String sentBy) {
        String text = message.path("text").asText("");
        String quick = message.path("quick_reply").path("payload").asText("");
        List<String> parts = new ArrayList<>();
        JsonNode reply = message.path("reply_to").path("story");
        if (!reply.isMissingNode()) {
            parts.add("[Respondió a una historia]");
        }
        for (JsonNode att : message.path("attachments")) {
            String type = att.path("type").asText("archivo");
            String label = switch (type) {
                case "image" -> "una foto";
                case "video" -> "un video";
                case "audio" -> "un audio";
                case "file" -> "un archivo";
                case "share", "ig_post", "ig_reel", "reel" -> "una publicación";
                case "story_mention" -> "una mención en su historia";
                case "location" -> "una ubicación";
                default -> type;
            };
            parts.add("[" + sentBy + " " + label + "]");
        }
        if (!text.isBlank()) {
            parts.add(text);
        } else if (!quick.isBlank()) {
            parts.add(quick);
        }
        if (message.path("is_unsupported").asBoolean(false) && parts.isEmpty()) {
            parts.add("[" + sentBy + " un mensaje que Meta no deja leer]");
        }
        return parts.isEmpty() ? "[" + sentBy + " un mensaje]" : String.join(" ", parts);
    }
}
