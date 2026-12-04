package com.fossiles.fossilescorebackend.application.service.whatsapp;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Chatbot de venta en línea por WhatsApp.
 * El webhook guarda cada mensaje del cliente con bot_state=PENDIENTE; cada 5 s este servicio junta los mensajes de un
 * mismo cliente (espera 4 s de silencio, porque la gente escribe en varios mensajes), arma el contexto con datos reales
 * del sistema (productos y precios que menciona, sus compras en kioscos, su garantía, la campaña que recibió) y
 * responde con el proveedor de IA configurado (OpenAI, modelo afinado de Fossiles, o Claude).
 * Si el cliente pide un asesor, el bot se pausa para ese contacto y lo marca con la etiqueta REQUIERE_ASESOR.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaChatbotService {

    static final String HANDOFF_MARK = "[ASESOR]";
    private static final Set<String> OPT_OUT_WORDS = Set.of("BAJA", "STOP", "NO MAS", "NO MÁS", "CANCELAR SUSCRIPCION");
    private static final Set<String> STOP_WORDS = Set.of("hola", "buenas", "buenos", "tardes", "noches", "dias", "favor",
            "gracias", "quiero", "quisiera", "tienen", "tiene", "tienes", "cuanto", "cuesta", "precio", "precios", "vale",
            "para", "como", "este", "esta", "estos", "estas", "donde", "busco", "necesito", "puedo", "pueden", "seria",
            "info", "informacion", "disponible", "hay", "algun", "alguna", "color", "colores", "talla", "tallas", "envio",
            "envios", "pago", "pagar", "comprar", "ustedes", "ahorita", "ahora", "tambien", "bueno", "claro", "perfecto");

    private final JdbcTemplate jdbc;
    private final WaSettingsService settings;
    private final WaStore store;
    private final AiChatClient ai;
    private final WhatsAppCloudClient client;
    private final WaDispatchService dispatch;
    private final PlatformTransactionManager transactionManager;

    // ------------------------------------------------------------------ entrada (webhook)

    /** Un mensaje de texto del cliente. phoneNumberId = número de Fossiles que lo recibió. */
    public void handleInbound(String phoneNumberId, String from, String profileName, String text, String metaId) {
        String phone = WaPhone.normalize(from);
        if (phone == null || (metaId != null && store.inboundExists(metaId))) {
            return; // Meta reintenta webhooks: no duplicar
        }
        String channel = channelFor(phoneNumberId);
        long contactId = store.upsertContact(phone, profileName, List.of(channel), null, null);
        store.touchInbound(contactId, channel);

        String upper = text == null ? "" : text.trim().toUpperCase(Locale.ROOT);
        if (OPT_OUT_WORDS.contains(upper)) {
            store.insertInbound(contactId, phone, channel, text, metaId, "OMITIDO");
            store.optOut(contactId);
            replyNow(contactId, phone, channel, "Listo, ya no te enviaremos promociones. Si necesitas algo, aquí estamos.");
            return;
        }
        Map<String, Object> contact = store.contact(contactId);
        boolean paused = contact != null && Boolean.TRUE.equals(contact.get("bot_paused"));
        String botState = settings.getBool(WaSettingsService.AI_ENABLED) && !paused ? "PENDIENTE" : null;
        store.insertInbound(contactId, phone, channel, text, metaId, botState);
    }

    public String channelFor(String phoneNumberId) {
        String kiosk = settings.get(WaSettingsService.KIOSK_PHONE_NUMBER_ID).trim();
        String online = settings.get(WaSettingsService.ONLINE_PHONE_NUMBER_ID).trim();
        if (phoneNumberId != null && !kiosk.isEmpty() && kiosk.equals(phoneNumberId.trim()) && !kiosk.equals(online)) {
            return WaStore.CH_KIOSCO;
        }
        return WaStore.CH_VENTA_LINEA;
    }

    // ------------------------------------------------------------------ respuestas del bot

    @Scheduled(fixedDelay = 5_000, initialDelay = 60_000)
    public void processPending() {
        if (!settings.tablesReady() || !settings.getBool(WaSettingsService.AI_ENABLED)) {
            return;
        }
        List<Long> contacts;
        try {
            contacts = jdbc.queryForList("SELECT contact_id FROM wa_message WHERE direction = 'IN' AND bot_state = 'PENDIENTE' "
                            + "GROUP BY contact_id HAVING MAX(created_at) <= ? ORDER BY MIN(created_at) LIMIT 10", Long.class,
                    Timestamp.valueOf(LocalDateTime.now().minusSeconds(4)));
        } catch (Exception ex) {
            return;
        }
        for (Long contactId : contacts) {
            try {
                // Reclamar los pendientes de este contacto (si otra instancia ya los tomó, no hace nada).
                Integer claimed = new TransactionTemplate(transactionManager).execute(s -> jdbc.update(
                        "UPDATE wa_message SET bot_state = 'PROCESANDO' WHERE contact_id = ? AND direction = 'IN' "
                                + "AND bot_state = 'PENDIENTE'", contactId));
                if (claimed == null || claimed == 0) {
                    continue;
                }
                answer(contactId);
            } catch (Exception ex) {
                log.warn("Chatbot: error respondiendo al contacto {}: {}", contactId, ex.getMessage());
                jdbc.update("UPDATE wa_message SET bot_state = 'ERROR' WHERE contact_id = ? AND bot_state = 'PROCESANDO'", contactId);
            }
        }
    }

    private void answer(long contactId) {
        Map<String, Object> contact = store.contact(contactId);
        if (contact == null) {
            return;
        }
        String phone = (String) contact.get("phone");
        String channel = contact.get("last_channel") != null ? contact.get("last_channel").toString() : WaStore.CH_VENTA_LINEA;
        List<AiChatClient.AiMessage> history = historyFor(contactId);
        String lastCustomerText = lastUserText(history);

        if (asksForHuman(lastCustomerText)) {
            handoff(contactId);
            replyNow(contactId, phone, channel, "Con gusto, en un momento un asesor de Fossiles te escribe por aquí.");
            store.setBotState(contactId, "PROCESANDO", "ASESOR");
            return;
        }
        String system = buildSystemPrompt(contactId, phone, recentCustomerText(history));
        AiChatClient.AiResult result = ai.chat(system, history);
        if (!result.ok()) {
            log.warn("Chatbot: la IA falló para {}: {}", phone, result.error());
            handoff(contactId);
            jdbc.update("UPDATE wa_message SET bot_state = 'ERROR', error = ? WHERE contact_id = ? AND bot_state = 'PROCESANDO'",
                    result.error(), contactId);
            return;
        }
        String reply = result.text();
        if (reply.startsWith(HANDOFF_MARK)) {
            reply = reply.substring(HANDOFF_MARK.length()).trim();
            handoff(contactId);
        }
        replyNow(contactId, phone, channel, reply);
        store.setBotState(contactId, "PROCESANDO", "RESPONDIDO");
    }

    /** Envía un texto libre (ventana de 24 h abierta porque el cliente escribió) y lo deja en la conversación. */
    public void replyNow(long contactId, String phone, String channel, String text) {
        String body = text.length() > 4000 ? text.substring(0, 4000) : text;
        String blocked = dispatch.blockReason(phone);
        if (blocked != null) {
            long id = store.enqueue(WaStore.Draft.builder().contactId(contactId).phone(phone).channel(channel)
                    .purpose(WaStore.P_CHATBOT).msgType("TEXT").body(body).build());
            store.markSkipped(id, blocked);
            return;
        }
        WhatsAppCloudClient.SendResult r = client.sendText(dispatch.phoneNumberIdFor(channel), phone, body);
        store.insertSentText(contactId, phone, channel, WaStore.P_CHATBOT, body, r.messageId(), r.error(), null);
    }

    private void handoff(long contactId) {
        store.setBotPaused(contactId, true);
        store.addTags(contactId, List.of("REQUIERE_ASESOR"));
    }

    private boolean asksForHuman(String text) {
        if (text == null) {
            return false;
        }
        String normalized = plain(text);
        for (String kw : settings.get(WaSettingsService.AI_HANDOFF_KEYWORDS).split(",")) {
            String k = plain(kw).trim();
            if (!k.isEmpty() && normalized.contains(k)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ prueba desde el sistema

    /**
     * «Probar bot» en Configuración: mismo prompt y contexto que en WhatsApp, sin enviar nada.
     * conversation: [{role: user|assistant, content}]; phone opcional para simular a un cliente con historial.
     */
    public Map<String, Object> test(List<Map<String, String>> conversation, String phone) {
        List<AiChatClient.AiMessage> history = new ArrayList<>();
        if (conversation != null) {
            for (Map<String, String> m : conversation) {
                history.add(new AiChatClient.AiMessage(m.get("role"), m.get("content")));
            }
        }
        String normalizedPhone = WaPhone.normalize(phone);
        Long contactId = null;
        if (normalizedPhone != null) {
            List<Long> ids = jdbc.queryForList("SELECT id FROM wa_contact WHERE phone = ?", Long.class, normalizedPhone);
            contactId = ids.isEmpty() ? null : ids.get(0);
        }
        String system = buildSystemPrompt(contactId, normalizedPhone, recentCustomerText(history));
        AiChatClient.AiResult result = ai.chat(system, history);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", result.ok());
        out.put("reply", result.text());
        out.put("error", result.error());
        out.put("provider", result.provider());
        out.put("model", result.model());
        out.put("handoff", result.text() != null && result.text().startsWith(HANDOFF_MARK));
        out.put("systemPrompt", system);
        return out;
    }

    // ------------------------------------------------------------------ contexto

    private List<AiChatClient.AiMessage> historyFor(long contactId) {
        int max = Math.max(2, Math.min(40, settings.getInt(WaSettingsService.AI_MAX_HISTORY, 12)));
        List<AiChatClient.AiMessage> history = new ArrayList<>();
        for (Map<String, Object> row : store.recentThread(contactId, max)) {
            String role = "IN".equals(row.get("direction")) ? "user" : "assistant";
            history.add(new AiChatClient.AiMessage(role, String.valueOf(row.get("body"))));
        }
        return history;
    }

    String buildSystemPrompt(Long contactId, String phone, String customerText) {
        StringBuilder sb = new StringBuilder(settings.get(WaSettingsService.AI_SYSTEM_PROMPT).trim());
        String storeInfo = settings.get(WaSettingsService.AI_STORE_INFO).trim();
        if (!storeInfo.isEmpty()) {
            sb.append("\n\nINFORMACIÓN DE LA TIENDA (horarios, envíos, pagos):\n").append(storeInfo);
        }
        sb.append("\n\nCONTEXTO DEL SISTEMA (datos reales de Fossiles al ")
                .append(LocalDateTime.now().toLocalDate()).append("):");
        String products = productContext(customerText);
        sb.append("\n").append(products);
        if (contactId != null) {
            String campaign = campaignContext(contactId);
            if (campaign != null) {
                sb.append("\n\nCAMPAÑA QUE RECIBIÓ ESTE CLIENTE:\n").append(campaign);
            }
            String warranty = warrantyContext(contactId);
            if (warranty != null) {
                sb.append("\n\nGARANTÍAS DEL CLIENTE:\n").append(warranty);
            }
            Map<String, Object> contact = store.contact(contactId);
            if (contact != null && contact.get("name") != null) {
                sb.append("\n\nNombre del cliente: ").append(contact.get("name"));
            }
        }
        if (phone != null) {
            String purchases = purchaseContext(phone);
            if (purchases != null) {
                sb.append("\n\nCOMPRAS ANTERIORES DEL CLIENTE EN KIOSCOS:\n").append(purchases);
            }
        }
        return sb.toString();
    }

    /** Productos cuyo nombre o categoría coincide con lo que escribe el cliente; si nada coincide, el resumen por categoría. */
    private String productContext(String customerText) {
        Set<String> words = keywords(customerText);
        String activeFilter = "COALESCE(UPPER(p.status), 'ACTIVE') NOT IN ('INACTIVE','INACTIVO','INACTIVA','DISCONTINUED',"
                + "'DESCONTINUADO') AND COALESCE(p.sale_price, 0) > 0";
        String norm = "LOWER(TRANSLATE(%s, 'ÁÉÍÓÚÜÑáéíóúüñ', 'AEIOUUNaeiouun'))";
        List<Map<String, Object>> rows = List.of();
        if (!words.isEmpty()) {
            StringBuilder where = new StringBuilder();
            List<Object> args = new ArrayList<>();
            for (String w : words) {
                if (where.length() > 0) {
                    where.append(" OR ");
                }
                where.append(String.format(norm, "p.name")).append(" LIKE ? OR ")
                        .append(String.format(norm, "COALESCE(c.name, '')")).append(" LIKE ?");
                args.add("%" + w + "%");
                args.add("%" + w + "%");
            }
            // Agrupado por nombre: varios códigos comparten nombre (p. ej. CINCHO CASUAL LEVIS), así cabe la categoría completa.
            rows = jdbc.queryForList("SELECT COALESCE(c.name, 'sin categoría') AS category, p.name, COUNT(*) AS n, "
                    + "STRING_AGG(p.code, ', ' ORDER BY p.code) AS codes, MIN(p.sale_price) AS min_price, "
                    + "MAX(p.sale_price) AS max_price, MIN(CASE WHEN p.discounted_price > 0 AND p.discounted_price < p.sale_price "
                    + "THEN p.discounted_price END) AS min_discount, COUNT(*) OVER () AS total_groups "
                    + "FROM product p LEFT JOIN product_category c ON c.id = p.category_id WHERE " + activeFilter
                    + " AND (" + where + ") GROUP BY COALESCE(c.name, 'sin categoría'), p.name "
                    + "ORDER BY 1, 2 LIMIT " + MAX_PRODUCT_GROUPS, args.toArray());
        }
        StringBuilder sb = new StringBuilder();
        if (!rows.isEmpty()) {
            sb.append("Productos relacionados con lo que pregunta (nombre, categoría, códigos y precio de venta). "
                    + "Es la lista completa de lo que coincide; si piden el catálogo, resúmelo por estilo y rango de precio:");
            for (Map<String, Object> r : rows) {
                long n = ((Number) r.get("n")).longValue();
                BigDecimal min = (BigDecimal) r.get("min_price");
                BigDecimal max = (BigDecimal) r.get("max_price");
                sb.append("\n- ").append(r.get("name")).append(" (").append(r.get("category")).append("; ")
                        .append(n == 1 ? "código " : n + " códigos: ").append(shortCodes(String.valueOf(r.get("codes"))))
                        .append("): ").append(WaKioskRemarketingService.money(min));
                if (max != null && max.compareTo(min) != 0) {
                    sb.append(" a ").append(WaKioskRemarketingService.money(max));
                }
                if (r.get("min_discount") instanceof BigDecimal d) {
                    sb.append(" (con descuento desde ").append(WaKioskRemarketingService.money(d)).append(")");
                }
            }
            long total = ((Number) rows.get(0).get("total_groups")).longValue();
            if (total > rows.size()) {
                sb.append("\n(Hay ").append(total - rows.size())
                        .append(" productos más que coinciden; pide al cliente que precise estilo, color o precio.)");
            }
            return sb.toString();
        }
        List<Map<String, Object>> cats = jdbc.queryForList("SELECT COALESCE(c.name, 'Otros') AS category, COUNT(*) AS n, "
                + "MIN(p.sale_price) AS min_price, MAX(p.sale_price) AS max_price FROM product p "
                + "LEFT JOIN product_category c ON c.id = p.category_id WHERE " + activeFilter
                + " GROUP BY COALESCE(c.name, 'Otros') ORDER BY COUNT(*) DESC LIMIT 25");
        sb.append("No mencionó un producto concreto. Catálogo por categoría (rango de precios):");
        for (Map<String, Object> c : cats) {
            sb.append("\n- ").append(c.get("category")).append(": ").append(c.get("n")).append(" productos, de ")
                    .append(WaKioskRemarketingService.money((BigDecimal) c.get("min_price"))).append(" a ")
                    .append(WaKioskRemarketingService.money((BigDecimal) c.get("max_price")));
        }
        return sb.toString();
    }

    private String campaignContext(long contactId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT c.name, c.bot_context, c.preview_text FROM wa_message m "
                + "JOIN wa_campaign c ON c.id = m.campaign_id WHERE m.contact_id = ? AND m.created_at >= ? "
                + "ORDER BY m.created_at DESC LIMIT 1", contactId, Timestamp.valueOf(LocalDateTime.now().minusDays(30)));
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> c = rows.get(0);
        StringBuilder sb = new StringBuilder("Campaña: ").append(c.get("name"));
        if (c.get("preview_text") != null) {
            sb.append("\nMensaje enviado: ").append(c.get("preview_text"));
        }
        if (c.get("bot_context") != null) {
            sb.append("\nDetalles para responder: ").append(c.get("bot_context"));
        }
        return sb.toString();
    }

    private String warrantyContext(long contactId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT sale_number, invoice_label, ends_on, status FROM wa_warranty "
                + "WHERE contact_id = ? AND status = 'ACTIVA' ORDER BY ends_on DESC LIMIT 3", contactId);
        if (rows.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> r : rows) {
            sb.append("- Factura ").append(r.get("invoice_label")).append(", garantía vigente hasta ").append(r.get("ends_on")).append("\n");
        }
        sb.append("Para hacer válida la garantía el cliente lleva el producto y su factura a cualquier kiosco.");
        return sb.toString();
    }

    private String purchaseContext(String phone) {
        String last8 = phone.length() >= 8 ? phone.substring(phone.length() - 8) : phone;
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT s.sale_date, i.product_name, i.color_name "
                + "FROM kiosk_sale s JOIN kiosk_sale_item i ON i.kiosk_sale_id = s.id "
                + "WHERE s.phone IS NOT NULL AND REGEXP_REPLACE(s.phone, '\\D', '', 'g') LIKE ? "
                + "AND COALESCE(s.status, '') <> 'VOID' ORDER BY s.sale_date DESC LIMIT 6", "%" + last8);
        if (rows.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> r : rows) {
            sb.append("- ").append(r.get("sale_date")).append(": ").append(r.get("product_name"));
            if (r.get("color_name") != null && !r.get("color_name").toString().isBlank()) {
                sb.append(" ").append(r.get("color_name"));
            }
            sb.append("\n");
        }
        return sb.toString().trim();
    }

    private static String lastUserText(List<AiChatClient.AiMessage> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            if ("user".equals(history.get(i).role())) {
                return history.get(i).content();
            }
        }
        return "";
    }

    /** Texto de los últimos 3 mensajes del cliente (para buscar productos). */
    private static String recentCustomerText(List<AiChatClient.AiMessage> history) {
        StringBuilder sb = new StringBuilder();
        int taken = 0;
        for (int i = history.size() - 1; i >= 0 && taken < 3; i--) {
            if ("user".equals(history.get(i).role())) {
                sb.append(' ').append(history.get(i).content());
                taken++;
            }
        }
        return sb.toString();
    }

    static Set<String> keywords(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text == null) {
            return out;
        }
        for (String raw : plain(text).split("[^a-z0-9]+")) {
            if (raw.length() < 4 || STOP_WORDS.contains(raw)) {
                continue;
            }
            String w = raw.endsWith("s") && raw.length() > 4 ? raw.substring(0, raw.length() - 1) : raw;
            out.add(w);
            if (out.size() >= 6) {
                break;
            }
        }
        return out;
    }

    /** Máximo de productos (agrupados por nombre) que se pasan a la IA en una respuesta. */
    static final int MAX_PRODUCT_GROUPS = 80;

    /** Los primeros códigos de un grupo; el resto se resume para no llenar el contexto. */
    static String shortCodes(String codes) {
        String[] parts = codes.split(", ");
        if (parts.length <= 4) {
            return codes;
        }
        return String.join(", ", java.util.Arrays.copyOf(parts, 4)) + " y " + (parts.length - 4) + " más";
    }

    static String plain(String text) {
        return Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD).replaceAll("\\p{M}", "");
    }
}
