package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Operaciones de las pantallas del módulo WhatsApp / Chatbot. Cada método valida permisos. */
@Service
@RequiredArgsConstructor
public class WaAdminService {

    private final JdbcTemplate jdbc;
    private final WaAccessGuard guard;
    private final WaSettingsService settings;
    private final WaStore store;
    private final WaDispatchService dispatch;
    private final WaKioskRemarketingService kioskRemarketing;
    private final WaChatbotService chatbot;
    private final WhatsAppCloudClient client;
    private final WaMediaService media;
    private final WaChatLabelService chatLabels;
    private final WaOrderService botOrders;
    private final PlatformTransactionManager transactionManager;

    // ------------------------------------------------------------------ configuración

    public Map<String, Object> getSettings() throws BusinessException {
        guard.assertCanEdit();
        Map<String, Object> out = settings.forDisplay();
        out.put("webhookPath", "/api/public/whatsapp/webhook");
        return out;
    }

    public Map<String, Object> updateSettings(Map<String, String> values) throws BusinessException {
        guard.assertCanEdit();
        settings.update(values, guard.currentUserId());
        return getSettings();
    }

    public Map<String, Object> clearSecret(String key) throws BusinessException {
        guard.assertCanEdit();
        settings.clearSecret(key, guard.currentUserId());
        return getSettings();
    }

    /** Resumen para el tablero del módulo. */
    public Map<String, Object> overview() throws BusinessException {
        guard.assertCanView();
        Map<String, Object> out = new LinkedHashMap<>();
        boolean ready = settings.tablesReady();
        out.put("tablesReady", ready);
        out.put("sendMode", settings.sendMode());
        out.put("aiEnabled", settings.getBool(WaSettingsService.AI_ENABLED));
        out.put("aiProvider", settings.get(WaSettingsService.AI_PROVIDER));
        out.put("aiModel", settings.get(WaSettingsService.AI_MODEL));
        out.put("metaConfigured", !settings.get(WaSettingsService.ACCESS_TOKEN).isBlank());
        out.put("kioskNumber", settings.get(WaSettingsService.KIOSK_DISPLAY_PHONE));
        out.put("onlineNumber", settings.get(WaSettingsService.ONLINE_DISPLAY_PHONE));
        if (!ready) {
            return out;
        }
        Timestamp since = Timestamp.valueOf(LocalDate.now().minusDays(30).atStartOfDay());
        out.put("byPurposeStatus", jdbc.queryForList("SELECT purpose, status, COUNT(*) AS n FROM wa_message "
                + "WHERE created_at >= ? GROUP BY purpose, status ORDER BY purpose, status", since));
        out.put("contacts", jdbc.queryForMap("SELECT COUNT(*) AS total, "
                + "COUNT(*) FILTER (WHERE opt_in AND opt_out_at IS NULL) AS opt_in, "
                + "COUNT(*) FILTER (WHERE tags LIKE '%,KIOSCO,%') AS kiosco, "
                + "COUNT(*) FILTER (WHERE tags LIKE '%,VENTA_LINEA,%') AS venta_linea, "
                + "COUNT(*) FILTER (WHERE tags LIKE '%,REQUIERE_ASESOR,%') AS requiere_asesor FROM wa_contact"));
        out.put("warranties", jdbc.queryForMap("SELECT COUNT(*) FILTER (WHERE status = 'ACTIVA' AND ends_on >= CURRENT_DATE) AS activas, "
                + "COUNT(*) FILTER (WHERE status = 'PENDIENTE_FACTURA') AS pendientes FROM wa_warranty"));
        out.put("queued", jdbc.queryForObject("SELECT COUNT(*) FROM wa_message WHERE status = 'EN_COLA'", Integer.class));
        // Tarjetas del resumen: lo que salió en 30 días, quién contestó la oferta, conversaciones vivas y fallidos de la semana.
        // Facturas, ofertas y fallidos salen de una sola pasada por los mensajes de 30 días (antes eran tres).
        Map<String, Object> cards = jdbc.queryForMap("SELECT "
                + "COUNT(*) FILTER (WHERE purpose = 'FACTURA' AND status IN ('ENVIADO', 'ENTREGADO', 'LEIDO')) AS invoices, "
                + "COUNT(*) FILTER (WHERE purpose = 'REMARKETING' AND status IN ('ENVIADO', 'ENTREGADO', 'LEIDO')) AS cross_sell, "
                + "COUNT(*) FILTER (WHERE status = 'FALLIDO' AND created_at >= ?) AS failed_week "
                + "FROM wa_message WHERE created_at >= ?",
                Timestamp.valueOf(LocalDate.now().minusDays(7).atStartOfDay()), since);
        out.put("invoicesSent", ((Number) cards.get("invoices")).intValue());
        out.put("crossSellSent", ((Number) cards.get("cross_sell")).intValue());
        out.put("crossSellReplied", jdbc.queryForObject("SELECT COUNT(DISTINCT m.contact_id) FROM wa_message m "
                + "WHERE m.purpose = 'REMARKETING' AND m.status IN ('ENVIADO', 'ENTREGADO', 'LEIDO') AND m.created_at >= ? "
                + "AND EXISTS (SELECT 1 FROM wa_message i WHERE i.contact_id = m.contact_id AND i.direction = 'IN' "
                + "AND i.created_at > COALESCE(m.sent_at, m.created_at))", Integer.class, since));
        out.put("openConversations", jdbc.queryForObject("SELECT COUNT(*) FROM wa_contact "
                + "WHERE last_inbound_at >= ?", Integer.class, Timestamp.valueOf(LocalDateTime.now().minusHours(24))));
        out.put("failedWeek", ((Number) cards.get("failed_week")).intValue());
        return out;
    }

    // ------------------------------------------------------------------ bitácora y cola

    public List<Map<String, Object>> messages(String purpose, String status, String channel, String phone, Integer days)
            throws BusinessException {
        guard.assertCanView();
        StringBuilder sql = new StringBuilder("SELECT m.id, m.contact_id, m.phone, m.direction, m.channel, m.purpose, "
                + "m.msg_type, m.template_name, m.body, m.status, m.error, m.source_type, m.source_id, m.campaign_id, "
                + "m.scheduled_at, m.sent_at, m.created_at, c.name AS contact_name FROM wa_message m "
                + "LEFT JOIN wa_contact c ON c.id = m.contact_id WHERE m.created_at >= ?");
        List<Object> args = new ArrayList<>();
        args.add(Timestamp.valueOf(LocalDate.now().minusDays(days == null || days <= 0 ? 30 : days).atStartOfDay()));
        if (notBlank(purpose)) {
            sql.append(" AND m.purpose = ?");
            args.add(purpose);
        }
        if (notBlank(status)) {
            sql.append(" AND m.status = ?");
            args.add(status);
        }
        if (notBlank(channel)) {
            sql.append(" AND m.channel = ?");
            args.add(channel);
        }
        if (notBlank(phone)) {
            sql.append(" AND m.phone LIKE ?");
            args.add("%" + phone.replaceAll("\\D", "") + "%");
        }
        sql.append(" ORDER BY COALESCE(m.sent_at, m.scheduled_at, m.created_at) DESC, m.id DESC LIMIT 500");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    public void retryMessage(long id) throws BusinessException {
        guard.assertCanEdit();
        if (store.requeue(id) == 0) {
            throw new BusinessException("Este mensaje no se puede reintentar: ya no está fallido, o Meta no lo entrega a este "
                    + "número (experimento de Meta o el cliente pidió no recibir promociones).");
        }
    }

    public void cancelMessage(long id) throws BusinessException {
        guard.assertCanEdit();
        store.cancel(id);
    }

    /**
     * «Enviar ahora»: un mensaje programado sale en este momento sin esperar su fecha (demostraciones y casos puntuales).
     * Respeta el modo de envío, los números de prueba y el permiso del cliente igual que la cola normal.
     */
    public Map<String, Object> sendMessageNow(long id) throws BusinessException {
        guard.assertCanEdit();
        if ("OFF".equals(settings.sendMode())) {
            throw new BusinessException("El envío está apagado (modo OFF). Cámbielo a TEST o LIVE en Configuración.");
        }
        if (!store.bringForward(id)) {
            throw new BusinessException("Ese mensaje ya no está en cola.");
        }
        new TransactionTemplate(transactionManager).execute(s -> dispatch.dispatchBatch());
        Map<String, Object> row = jdbc.queryForMap("SELECT status, error FROM wa_message WHERE id = ?", id);
        Map<String, Object> result = new java.util.HashMap<>();
        result.put("status", row.get("status"));
        result.put("error", row.get("error"));
        return result;
    }

    public Map<String, Object> processQueueNow() throws BusinessException {
        guard.assertCanEdit();
        if ("OFF".equals(settings.sendMode())) {
            throw new BusinessException("El envío está apagado (modo OFF). Cámbielo a TEST o LIVE en Configuración.");
        }
        Integer taken = new TransactionTemplate(transactionManager).execute(s -> dispatch.dispatchBatch());
        return Map.of("processed", taken == null ? 0 : taken);
    }

    /** Envío de prueba para validar la conexión con Meta. Solo a números de prueba salvo en LIVE. */
    public Map<String, Object> testSend(Map<String, Object> body) throws BusinessException {
        guard.assertCanEdit();
        String phone = WaPhone.normalize(str(body.get("phone")));
        if (phone == null) {
            throw new BusinessException("Teléfono inválido.");
        }
        if (!"LIVE".equals(settings.sendMode()) && !dispatch.testPhones().contains(phone)) {
            throw new BusinessException("Agregue el número a «Números de prueba» antes de enviarle.");
        }
        String channel = str(body.get("channel")) == null ? WaStore.CH_KIOSCO : str(body.get("channel"));
        String template = str(body.get("templateName"));
        WhatsAppCloudClient.SendResult r;
        List<String> params = new ArrayList<>();
        if (body.get("params") instanceof List<?> l) {
            for (Object o : l) {
                params.add(o == null ? "" : o.toString());
            }
        }
        if (template != null) {
            r = client.sendTemplate(dispatch.phoneNumberIdFor(channel), phone, template,
                    str(body.get("templateLang")) == null ? "es" : str(body.get("templateLang")), params);
        } else {
            r = client.sendText(dispatch.phoneNumberIdFor(channel), phone,
                    str(body.get("text")) == null ? "Prueba de conexión desde el sistema Fossiles." : str(body.get("text")));
        }
        long contactId = store.upsertContact(phone, null, List.of(), null, null);
        store.insertSentText(contactId, phone, channel, WaStore.P_MANUAL,
                template != null ? "[Plantilla " + template + "] " + String.join(" | ", params) : str(body.get("text")),
                r.messageId(), r.error(), guard.currentUserId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", r.ok());
        out.put("messageId", r.messageId());
        out.put("error", r.error());
        return out;
    }

    // ------------------------------------------------------------------ conversaciones

    /** Mensajes que sí le llegaron al cliente (del bot, de un asesor o de la app): cuentan como respuesta. */
    private static final String SENT = "('ENVIADO','ENTREGADO','LEIDO')";

    /** El cliente escribió y nadie le ha contestado después (ni bot ni asesor). */
    private static final String UNANSWERED = "(c.last_inbound_at IS NOT NULL AND c.blocked_at IS NULL AND NOT EXISTS ("
            + "SELECT 1 FROM wa_message o WHERE o.contact_id = c.id AND o.direction = 'OUT' AND o.status IN " + SENT
            + " AND COALESCE(o.sent_at, o.created_at) >= c.last_inbound_at))";

    /** Quién mandó lo último que le llegó al cliente (CHATBOT, MANUAL, ASESORA_APP, una plantilla…); las notas no cuentan. */
    private static final String LAST_OUT = "(SELECT o.purpose FROM wa_message o WHERE o.contact_id = c.id AND o.direction = 'OUT' "
            + "AND o.msg_type <> 'NOTE' AND o.status IN " + SENT + " ORDER BY o.created_at DESC, o.id DESC LIMIT 1)";

    /**
     * Ya se le vendió: hay una venta creada desde este chat (pedido del bot confirmado o venta que registró el asesor)
     * y el cliente no ha vuelto a escribir después. Si escribe de nuevo, el chat regresa a su estado normal.
     */
    private static final String SOLD = "EXISTS (SELECT 1 FROM wa_order s WHERE s.contact_id = c.id AND s.status = 'VENTA_CREADA' "
            + "AND s.resolved_at IS NOT NULL AND (c.last_inbound_at IS NULL OR s.resolved_at >= c.last_inbound_at))";

    /**
     * Quién tiene el chat (lleva un «?»: la hora de ahora, para la pausa del bot):
     * POR_ATENDER = pidió asesor o nadie le ha contestado; ASESOR = lo lleva una persona (contestó ella o el bot está
     * en pausa); BOT = lo último se lo contestó el asistente; OTRO = bloqueados y chats que solo recibieron plantillas.
     */
    private static final String STATUS = "(CASE WHEN c.blocked_at IS NOT NULL THEN 'OTRO' "
            + "WHEN " + SOLD + " THEN 'VENDIDO' "
            + "WHEN COALESCE(c.tags, '') LIKE '%,REQUIERE_ASESOR,%' OR " + UNANSWERED + " THEN 'POR_ATENDER' "
            + "WHEN COALESCE(c.bot_paused, FALSE) OR c.bot_paused_until > ? OR " + LAST_OUT + " IN ('"
            + WaStore.P_MANUAL + "','" + WaStore.P_ADVISOR_APP + "') THEN 'ASESOR' "
            + "WHEN " + LAST_OUT + " = '" + WaStore.P_CHATBOT + "' THEN 'BOT' ELSE 'OTRO' END)";

    private static final Set<String> STATUSES = Set.of("POR_ATENDER", "BOT", "ASESOR", "VENDIDO", "OTRO");

    /**
     * Qué trajo al cliente: lo último que recibió antes de escribir por última vez. Un anuncio de Meta (mensaje
     * ANUNCIO), la factura de un kiosco, una campaña u oferta, o un aviso de su pedido de la tienda web.
     */
    private static final String SOURCE_JOIN = "LEFT JOIN LATERAL (SELECT t.msg_type, t.purpose, t.template_params FROM wa_message t "
            + "WHERE t.contact_id = c.id AND t.created_at <= c.last_inbound_at AND ((t.direction = 'IN' AND t.msg_type = '"
            + WaStore.T_AD + "') OR (t.direction = 'OUT' AND t.status IN " + SENT + " AND t.purpose IN ('" + WaStore.P_INVOICE + "','"
            + WaStore.P_CROSS_SELL + "','" + WaStore.P_CAMPAIGN + "','" + WaStore.P_BIRTHDAY + "',"
            + "'PEDIDO_WEB','GUIA_WEB','CONFIRMADO_WEB','CANCELADO_WEB','SIN_TERMINAR_WEB'))) "
            + "ORDER BY t.created_at DESC, t.id DESC LIMIT 1) src ON TRUE ";

    private static final String SOURCE = "(CASE WHEN src.msg_type = '" + WaStore.T_AD + "' THEN 'ANUNCIO' "
            + "WHEN src.purpose = '" + WaStore.P_INVOICE + "' THEN 'KIOSCO' "
            + "WHEN src.purpose IN ('" + WaStore.P_CROSS_SELL + "','" + WaStore.P_CAMPAIGN + "','" + WaStore.P_BIRTHDAY + "') THEN 'CAMPANA' "
            + "WHEN src.purpose IS NOT NULL THEN 'TIENDA' ELSE 'DIRECTO' END)";

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    public List<Map<String, Object>> conversations(String search, String tag, Boolean needsAdvisor) throws BusinessException {
        return conversations(search, tag, needsAdvisor, null);
    }

    public List<Map<String, Object>> conversations(String search, String tag, Boolean needsAdvisor, Boolean unanswered)
            throws BusinessException {
        return conversations(search, tag, needsAdvisor, unanswered, null);
    }

    /**
     * Bandeja de conversaciones. Cada chat trae «status» (quién lo tiene), «source» (qué lo trajo: ANUNCIO, KIOSCO,
     * CAMPANA, TIENDA o DIRECTO) y «source_detail» (el título del anuncio). «status» filtra por quién lo tiene, para
     * que «Por atender» no se corte por el tope de 300 chats.
     */
    public List<Map<String, Object>> conversations(String search, String tag, Boolean needsAdvisor, Boolean unanswered,
                                                   String status) throws BusinessException {
        guard.assertCanView();
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        StringBuilder sql = new StringBuilder("SELECT c.id, c.phone, c.name, c.tags, c.opt_in, c.bot_paused, c.bot_paused_until, c.last_channel, "
                + "c.platform, c.customer_phone, c.blocked_at, " + UNANSWERED + " AS unanswered, "
                + "(c.last_inbound_at > ?) AS window_open, "
                + "c.last_inbound_at, lm.body AS last_body, lm.direction AS last_direction, lm.created_at AS last_at, "
                + "lm.msg_type AS last_type, " + STATUS + " AS status, " + SOURCE + " AS source, "
                + "(CASE WHEN src.msg_type = '" + WaStore.T_AD + "' THEN src.template_params END) AS source_card "
                + "FROM wa_contact c JOIN LATERAL (SELECT body, direction, created_at, msg_type FROM wa_message m "
                + "WHERE m.contact_id = c.id AND m.status NOT IN ('CANCELADO') ORDER BY m.created_at DESC, m.id DESC LIMIT 1) lm ON TRUE "
                + SOURCE_JOIN
                + "WHERE EXISTS (SELECT 1 FROM wa_message i WHERE i.contact_id = c.id AND i.direction = 'IN')");
        List<Object> args = new ArrayList<>();
        args.add(Timestamp.valueOf(LocalDateTime.now().minusHours(24)));
        args.add(now);
        appendContactFilters(sql, args, search, tag);
        if (Boolean.TRUE.equals(needsAdvisor)) {
            sql.append(" AND c.tags LIKE '%,REQUIERE_ASESOR,%'");
        }
        if (Boolean.TRUE.equals(unanswered)) {
            sql.append(" AND ").append(UNANSWERED);
        }
        String wanted = status == null ? "" : status.trim().toUpperCase();
        if (STATUSES.contains(wanted)) {
            sql.append(" AND ").append(STATUS).append(" = ?");
            args.add(now);
            args.add(wanted);
        }
        sql.append(" ORDER BY lm.created_at DESC LIMIT 300");
        List<Map<String, Object>> rows = jdbc.queryForList(sql.toString(), args.toArray());
        for (Map<String, Object> row : rows) {
            Object card = row.remove("source_card");
            String detail = null;
            if (card != null) {
                try {
                    com.fasterxml.jackson.databind.JsonNode json = JSON.readTree(card.toString());
                    detail = json.path("headline").asText("").trim();
                    if (detail.isEmpty()) {
                        detail = json.path("body").asText("").trim();
                    }
                    detail = detail.isEmpty() ? null : detail.length() > 60 ? detail.substring(0, 60) + "…" : detail;
                } catch (Exception ignored) {
                    // tarjeta ilegible: el chat igual sale como «Anuncio», sin título
                }
            }
            row.put("source_detail", detail);
        }
        return rows;
    }

    /** Cuántos chats hay en cada pestaña de la bandeja: por atender, con el bot y con asesor. */
    public Map<String, Object> conversationCounts() throws BusinessException {
        guard.assertCanView();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pending", 0L);
        out.put("bot", 0L);
        out.put("advisor", 0L);
        out.put("sold", 0L);
        jdbc.query("SELECT x.status, COUNT(*) AS n FROM (SELECT " + STATUS + " AS status FROM wa_contact c "
                + "WHERE EXISTS (SELECT 1 FROM wa_message i WHERE i.contact_id = c.id AND i.direction = 'IN')) x GROUP BY x.status",
                rs -> {
                    String key = switch (rs.getString("status")) {
                        case "POR_ATENDER" -> "pending";
                        case "BOT" -> "bot";
                        case "ASESOR" -> "advisor";
                        case "VENDIDO" -> "sold";
                        default -> null;
                    };
                    if (key != null) {
                        out.put(key, rs.getLong("n"));
                    }
                }, Timestamp.valueOf(LocalDateTime.now()));
        return out;
    }

    /**
     * Pulso del chat en vivo: el id del último mensaje guardado (entrante o saliente). La pantalla de Conversaciones lo
     * consulta cada par de segundos y solo recarga la bandeja y el chat abierto cuando cambia.
     */
    public Map<String, Object> conversationsPulse() throws BusinessException {
        guard.assertCanView();
        Long last = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM wa_message", Long.class);
        return Map.of("lastId", last == null ? 0L : last);
    }

    /**
     * Cola liviana para el aviso con sonido: quién espera asesor y cuándo escribió por última vez, y en «messages» los
     * mensajes nuevos que el bot no va a contestar (bot_state vacío: está apagado en general, en esa red o en ese chat).
     * «lastMessageId» es hasta dónde se leyó: la pantalla solo avisa de los mensajes con id mayor al de su vuelta anterior.
     * La consulta cada pocos segundos el navegador de quien tiene activado el aviso en Marketing > WhatsApp.
     */
    public Map<String, Object> advisorQueue() throws BusinessException {
        guard.assertCanView();
        // Esta cola se consulta cada pocos segundos: los que esperan y cuántos son en total salen de una sola consulta
        // (el total va en «total_waiting» de cada fila) y el último texto se busca solo para los 20 que se muestran.
        List<Map<String, Object>> items = jdbc.queryForList("SELECT w.contact_id, w.name, w.phone, w.last_inbound_at, "
                + "(SELECT m.body FROM wa_message m WHERE m.contact_id = w.contact_id AND m.direction = 'IN' "
                + "ORDER BY m.created_at DESC, m.id DESC LIMIT 1) AS last_text, w.total_waiting "
                + "FROM (SELECT c.id AS contact_id, c.name, c.phone, c.last_inbound_at, COUNT(*) OVER () AS total_waiting "
                + "FROM wa_contact c WHERE c.tags LIKE '%,REQUIERE_ASESOR,%' AND c.blocked_at IS NULL "
                + "ORDER BY c.last_inbound_at DESC NULLS LAST LIMIT 20) w ORDER BY w.last_inbound_at DESC NULLS LAST");
        long count = 0;
        for (Map<String, Object> item : items) {
            Object total = item.remove("total_waiting");
            count = total instanceof Number n ? n.longValue() : count;
        }
        Long last = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM wa_message", Long.class);
        long lastId = last == null ? 0L : last;
        // Solo entre los últimos 500 mensajes de la bitácora: se consulta cada pocos segundos y no debe recorrerla toda.
        List<Map<String, Object>> messages = jdbc.queryForList("SELECT m.id AS message_id, m.contact_id, c.name, c.phone, "
                + "m.body AS last_text, m.msg_type FROM wa_message m JOIN wa_contact c ON c.id = m.contact_id "
                + "WHERE m.id > ? AND m.direction = 'IN' AND m.bot_state IS NULL AND c.blocked_at IS NULL "
                + "AND COALESCE(c.tags, '') NOT LIKE '%,REQUIERE_ASESOR,%' ORDER BY m.id DESC LIMIT 20", lastId - 500);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", (int) count);
        out.put("items", items);
        out.put("messages", messages);
        out.put("lastMessageId", lastId);
        return out;
    }

    public Map<String, Object> thread(long contactId) throws BusinessException {
        guard.assertCanView();
        Map<String, Object> contact = store.contact(contactId);
        if (contact == null) {
            throw new BusinessException("Contacto no encontrado.");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("contact", contact);
        out.put("messages", jdbc.queryForList("SELECT id, direction, channel, purpose, msg_type, template_name, template_params, body, status, "
                + "error, bot_state, scheduled_at, sent_at, created_at FROM wa_message WHERE contact_id = ? "
                + "ORDER BY COALESCE(sent_at, created_at), id LIMIT 500", contactId));
        out.put("warranties", jdbc.queryForList("SELECT * FROM wa_warranty WHERE contact_id = ? ORDER BY id DESC", contactId));
        boolean social = WaSocialClient.isSocial(String.valueOf(contact.get("phone")));
        // Messenger / Instagram: sus compras salen por el celular que dio en el chat (si lo dio).
        Object purchasePhone = social ? contact.get("customer_phone") : contact.get("phone");
        out.put("purchases", purchasePhone == null ? List.of() : kioskPurchases(String.valueOf(purchasePhone)));
        Object last = contact.get("last_inbound_at");
        out.put("windowOpen", last instanceof Timestamp t && t.toLocalDateTime().isAfter(LocalDateTime.now().minusHours(24)));
        // Fuera de las 24 h una persona todavía puede contestar en Messenger / Instagram (etiqueta HUMAN_AGENT, 7 días).
        out.put("humanWindowOpen", social && last instanceof Timestamp t2 && t2.toLocalDateTime().isAfter(LocalDateTime.now().minusDays(7)));
        out.put("platform", social ? WaSocialClient.platformOf(String.valueOf(contact.get("phone"))) : "WHATSAPP");
        // En modo TEST/OFF ni el bot ni el asesor pueden escribirle a este número: la pantalla lo avisa.
        out.put("sendBlocked", dispatch.blockReason(String.valueOf(contact.get("phone"))));
        out.put("botPausedNow", WaStore.botPaused(contact));
        // Pedidos que tomó el bot y siguen sin confirmar: el asesor los confirma aquí mismo o en Ventas en línea.
        out.put("pendingOrders", botOrders.pendingFor(contactId));
        out.put("aiCost", aiCostOf(contactId));
        return out;
    }

    /** Lo que ha costado la IA en esta conversación (tokens y US$ estimados); null si aún no hay tabla wa_ai_usage. */
    private Map<String, Object> aiCostOf(long contactId) {
        try {
            return jdbc.queryForMap("SELECT COUNT(*) FILTER (WHERE purpose = 'BOT') AS replies, "
                    + "COALESCE(SUM(input_tokens), 0) AS input_tokens, COALESCE(SUM(output_tokens), 0) AS output_tokens, "
                    + "SUM(cost_usd) AS cost_usd FROM wa_ai_usage WHERE contact_id = ? AND purpose IN ('BOT', 'CORRECCION')",
                    contactId);
        } catch (Exception ex) {
            return null;
        }
    }

    /** Últimas compras en kiosco con ese celular (se compara por los últimos 8 dígitos), para el panel del contacto. */
    private List<Map<String, Object>> kioskPurchases(String phone) {
        String digits = phone == null ? "" : phone.replaceAll("\\D", "");
        if (digits.length() < 8) {
            return List.of();
        }
        String last8 = digits.substring(digits.length() - 8);
        return jdbc.queryForList("SELECT s.id AS sale_id, s.sale_date, i.product_name, i.color_name "
                + "FROM kiosk_sale s JOIN kiosk_sale_item i ON i.kiosk_sale_id = s.id "
                + "WHERE s.phone IS NOT NULL AND REGEXP_REPLACE(s.phone, '\\D', '', 'g') LIKE ? "
                + "AND COALESCE(s.status, '') <> 'VOID' ORDER BY s.sale_date DESC, s.id DESC LIMIT 8", "%" + last8);
    }

    /** Respuesta manual de un asesor (texto libre: solo dentro de las 24 h de la ventana de Meta). */
    public Map<String, Object> reply(long contactId, String text) throws BusinessException {
        guard.assertCanView();
        if (text == null || text.isBlank()) {
            throw new BusinessException("Escriba el mensaje.");
        }
        Map<String, Object> contact = replyTarget(contactId);
        String phone = (String) contact.get("phone");
        String channel = contact.get("last_channel") == null ? WaStore.CH_VENTA_LINEA : contact.get("last_channel").toString();
        WhatsAppCloudClient.SendResult r = client.sendText(dispatch.phoneNumberIdFor(channel), phone, text.trim());
        store.insertSentText(contactId, phone, channel, WaStore.P_MANUAL, text.trim(), r.messageId(), r.error(), guard.currentUserId());
        return afterManualReply(contactId, r);
    }

    /** Foto que manda un asesor (con texto opcional como pie). Mismas reglas de ventana que el texto libre. */
    public Map<String, Object> replyImage(long contactId, org.springframework.web.multipart.MultipartFile file, String text)
            throws BusinessException {
        guard.assertCanView();
        replyTarget(contactId);
        return sendImage(contactId, media.saveUpload(file), text);
    }

    /** Foto ya subida (las de una respuesta rápida): se manda por su enlace, sin volver a subirla. */
    public Map<String, Object> replyImageLink(long contactId, String link, String text) throws BusinessException {
        guard.assertCanView();
        return sendImage(contactId, link.strip(), text);
    }

    private Map<String, Object> sendImage(long contactId, String link, String text) throws BusinessException {
        Map<String, Object> contact = replyTarget(contactId);
        String phone = (String) contact.get("phone");
        String channel = contact.get("last_channel") == null ? WaStore.CH_VENTA_LINEA : contact.get("last_channel").toString();
        String caption = text == null || text.isBlank() ? null : text.trim();
        WhatsAppCloudClient.SendResult r = client.sendImage(dispatch.phoneNumberIdFor(channel), phone, link, caption);
        store.insertSentImage(contactId, phone, channel, WaStore.P_MANUAL, link, caption, r.messageId(), r.error(),
                guard.currentUserId());
        return afterManualReply(contactId, r);
    }

    /** El asesor tomó el chat: el bot no le contesta encima durante ADVISOR_PAUSE_MINUTES. */
    private Map<String, Object> afterManualReply(long contactId, WhatsAppCloudClient.SendResult r) throws BusinessException {
        if (!r.ok()) {
            throw new BusinessException(r.error());
        }
        int minutes = settings.getInt(WaSettingsService.ADVISOR_PAUSE_MINUTES, 120);
        if (minutes > 0) {
            store.pauseBotUntil(contactId, LocalDateTime.now().plusMinutes(minutes));
        }
        return thread(contactId);
    }

    /** Contacto al que un asesor puede escribirle ahora (ventana de Meta abierta y envío permitido), o el motivo. */
    private Map<String, Object> replyTarget(long contactId) throws BusinessException {
        Map<String, Object> contact = store.contact(contactId);
        if (contact == null) {
            throw new BusinessException("Contacto no encontrado.");
        }
        Object last = contact.get("last_inbound_at");
        String phone = (String) contact.get("phone");
        boolean social = WaSocialClient.isSocial(phone);
        // WhatsApp: 24 h. Messenger / Instagram: una persona puede contestar hasta 7 días (etiqueta HUMAN_AGENT).
        LocalDateTime limit = social ? LocalDateTime.now().minusDays(7) : LocalDateTime.now().minusHours(24);
        if (!(last instanceof Timestamp t) || t.toLocalDateTime().isBefore(limit)) {
            throw new BusinessException(social
                    ? "Pasaron más de 7 días desde el último mensaje del cliente: Meta ya no deja escribirle por esta red."
                    : "Pasaron más de 24 h desde el último mensaje del cliente: Meta solo permite escribirle con una plantilla.");
        }
        String blocked = dispatch.blockReason(phone);
        if (blocked != null) {
            throw new BusinessException(blocked + ".");
        }
        return contact;
    }

    /** Pausar / reanudar el bot para un cliente. Reanudar quita REQUIERE_ASESOR. */
    /** Etiquetas que el asesor pone desde el chat; las demás se administran en Contactos y etiquetas. */
    private static final java.util.Set<String> CHAT_LABELS = java.util.Set.of(
            WaStore.CH_VENTA_LINEA, WaStore.CH_KIOSCO, "SEGUIMIENTO", "REQUIERE_ASESOR");

    /**
     * Pone o quita una etiqueta desde el chat. Basta el permiso de ver (el mismo con el que el asesor contesta) y solo
     * toca esa etiqueta, así dos asesores a la vez no se pisan el resto.
     */
    public Map<String, Object> setChatLabel(long contactId, String tag, boolean on) throws BusinessException {
        guard.assertCanView();
        String label = WaStore.normalizeTag(tag);
        if (!CHAT_LABELS.contains(label) && !chatLabels.exists(label)) {
            throw new BusinessException("Esa etiqueta no se puede poner desde el chat.");
        }
        if (store.contact(contactId) == null) {
            throw new BusinessException("Contacto no encontrado.");
        }
        if (on) {
            store.addTag(contactId, label);
        } else {
            store.removeTag(contactId, label);
        }
        return thread(contactId);
    }

    /**
     * «Que conteste el bot»: el asesor elige chats para que el bot los atienda. Con {@code on} el chat queda con la
     * etiqueta BOT_ATIENDE (el bot lo sigue atendiendo solo, aunque esté en «solo números de prueba»), se le quita la
     * pausa y los mensajes del cliente que nadie contestó vuelven a la cola del bot. Sin {@code on} se le quita.
     * Cada chat que no se puede (bloqueado, envío apagado, más de 24 h) vuelve con su motivo.
     */
    public Map<String, Object> botTake(List<Long> contactIds, boolean on) throws BusinessException {
        guard.assertCanEdit();
        if (contactIds == null || contactIds.isEmpty()) {
            throw new BusinessException("Elige al menos un chat.");
        }
        if (contactIds.size() > 50) {
            throw new BusinessException("Elige máximo 50 chats a la vez.");
        }
        if (on && !settings.getBool(WaSettingsService.AI_ENABLED)) {
            throw new BusinessException("El bot está apagado. Enciéndelo en Configuración > Asistente con IA.");
        }
        List<Map<String, Object>> results = new ArrayList<>();
        int taken = 0;
        for (Long id : contactIds) {
            if (id == null) {
                continue;
            }
            Map<String, Object> contact = store.contact(id);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("contactId", id);
            results.add(r);
            if (contact == null) {
                r.put("ok", false);
                r.put("reason", "Contacto no encontrado.");
                continue;
            }
            String phone = String.valueOf(contact.get("phone"));
            r.put("name", contact.get("name") != null ? contact.get("name") : WaPhone.pretty(phone));
            if (!on) {
                store.removeTag(id, WaStore.TAG_BOT_CHAT);
                jdbc.update("UPDATE wa_message SET bot_state = NULL WHERE contact_id = ? AND direction = 'IN' "
                        + "AND bot_state = 'PENDIENTE'", id);
                r.put("ok", true);
                taken++;
                continue;
            }
            String blocked = dispatch.blockReason(phone);
            if (blocked == null && !(contact.get("last_inbound_at") instanceof Timestamp t
                    && t.toLocalDateTime().isAfter(LocalDateTime.now().minusHours(24)))) {
                blocked = "Pasaron más de 24 horas desde su último mensaje: ya no se le puede contestar con texto.";
            }
            if (blocked != null) {
                r.put("ok", false);
                r.put("reason", blocked);
                continue;
            }
            store.addTag(id, WaStore.TAG_BOT_CHAT);
            store.setBotPaused(id, false);
            store.removeTag(id, "REQUIERE_ASESOR");
            // Lo que el cliente escribió después de la última respuesta que sí le llegó: eso es lo que el bot contesta.
            int queued = jdbc.update("UPDATE wa_message m SET bot_state = 'PENDIENTE' WHERE m.contact_id = ? AND m.direction = 'IN' "
                    + "AND (m.bot_state IS NULL OR m.bot_state IN ('ASESOR', 'ERROR')) AND m.created_at > COALESCE(("
                    + "SELECT MAX(COALESCE(o.sent_at, o.created_at)) FROM wa_message o WHERE o.contact_id = ? "
                    + "AND o.direction = 'OUT' AND o.status IN " + SENT + "), TIMESTAMP '1970-01-01')", id, id);
            r.put("ok", true);
            r.put("queued", queued);
            taken++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taken", taken);
        out.put("skipped", results.size() - taken);
        out.put("results", results);
        return out;
    }

    public Map<String, Object> setBotPaused(long contactId, boolean paused) throws BusinessException {
        guard.assertCanView();
        store.setBotPaused(contactId, paused);
        if (!paused) {
            store.removeTag(contactId, "REQUIERE_ASESOR");
        }
        return thread(contactId);
    }

    /**
     * Bloquear / desbloquear. El bloqueo del sistema siempre queda; además se pide a Meta y, si no lo acepta (p. ej.
     * WhatsApp fuera de las 24 h), «metaError» dice por qué. En modo TEST/OFF solo se toca Meta para números de prueba,
     * para no bloquear de verdad a un cliente desde un ambiente de pruebas.
     */
    public Map<String, Object> setBlocked(long contactId, boolean blocked) throws BusinessException {
        guard.assertCanEdit();
        Map<String, Object> contact = store.contact(contactId);
        if (contact == null) {
            throw new BusinessException("Contacto no encontrado.");
        }
        String phone = (String) contact.get("phone");
        String channel = contact.get("last_channel") == null ? WaStore.CH_VENTA_LINEA : contact.get("last_channel").toString();
        store.setBlocked(contactId, blocked);
        String mode = settings.sendMode();
        boolean useMeta = "LIVE".equals(mode) || ("TEST".equals(mode) && dispatch.testPhones().contains(phone));
        String metaError = useMeta
                ? client.setBlocked(dispatch.phoneNumberIdFor(channel), phone, blocked)
                : "No se avisó a Meta: el envío está en modo " + mode + " y este no es un número de prueba.";
        Map<String, Object> out = thread(contactId);
        out.put("metaError", metaError);
        return out;
    }

    // ------------------------------------------------------------------ contactos

    public List<Map<String, Object>> contacts(String search, String tag, Boolean optInOnly) throws BusinessException {
        guard.assertCanView();
        StringBuilder sql = new StringBuilder("SELECT c.*, (SELECT COUNT(*) FROM wa_message m WHERE m.contact_id = c.id) AS messages "
                + "FROM wa_contact c WHERE 1=1");
        List<Object> args = new ArrayList<>();
        appendContactFilters(sql, args, search, tag);
        if (Boolean.TRUE.equals(optInOnly)) {
            sql.append(" AND c.opt_in AND c.opt_out_at IS NULL");
        }
        sql.append(" ORDER BY c.updated_at DESC LIMIT 1000");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    public List<Map<String, Object>> tags() throws BusinessException {
        guard.assertCanView();
        return jdbc.queryForList("SELECT tag, COUNT(*) AS n FROM (SELECT UNNEST(STRING_TO_ARRAY(TRIM(BOTH ',' FROM tags), ',')) AS tag "
                + "FROM wa_contact) t WHERE tag <> '' GROUP BY tag ORDER BY n DESC, tag");
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> updateContact(long contactId, Map<String, Object> body) throws BusinessException {
        guard.assertCanEdit();
        if (store.contact(contactId) == null) {
            throw new BusinessException("Contacto no encontrado.");
        }
        if (body.containsKey("name")) {
            jdbc.update("UPDATE wa_contact SET name = ?, updated_at = ? WHERE id = ?", str(body.get("name")),
                    Timestamp.valueOf(LocalDateTime.now()), contactId);
        }
        if (body.containsKey("tags")) {
            store.setTags(contactId, WaCampaignService.splitTags(str(body.get("tags"))));
        }
        if (body.containsKey("gender")) {
            String gender = str(body.get("gender"));
            if (gender == null) {
                store.clearProfile(contactId, true, false);
            } else if (WaStore.normalizeGender(gender) == null) {
                throw new BusinessException("El sexo debe ser HOMBRE o MUJER.");
            } else {
                store.setProfile(contactId, gender, null, null);
            }
        }
        if (body.containsKey("birthDay") || body.containsKey("birthMonth")) {
            Integer day = intOrNull(body.get("birthDay"));
            Integer month = intOrNull(body.get("birthMonth"));
            if (day == null && month == null) {
                store.clearProfile(contactId, false, true);
            } else if (!WaStore.validBirthday(day, month)) {
                throw new BusinessException("El cumpleaños necesita un día y un mes válidos.");
            } else {
                store.setProfile(contactId, null, day, month);
            }
        }
        if (body.containsKey("birthYear")) {
            Integer year = intOrNull(body.get("birthYear"));
            if (year != null && !WaStore.validBirthYear(year)) {
                throw new BusinessException("El año de nacimiento no es válido.");
            }
            store.setBirthYear(contactId, year, true);
        }
        if (body.containsKey("tags")) {
            // Si alguien quitó a mano HOMBRE / MUJER / CUMPLE_MM, vuelven a salir de los datos guardados.
            store.syncProfileTags(contactId);
        }
        if (body.get("optIn") instanceof Boolean optIn) {
            if (optIn) {
                jdbc.update("UPDATE wa_contact SET opt_in = TRUE, opt_in_at = COALESCE(opt_in_at, ?), "
                                + "opt_in_source = COALESCE(opt_in_source, 'Marcado manual'), opt_out_at = NULL WHERE id = ?",
                        Timestamp.valueOf(LocalDateTime.now()), contactId);
            } else {
                store.optOut(contactId);
            }
        }
        return store.contact(contactId);
    }

    /**
     * Trae a wa_contact los teléfonos de ventas de kioscos y ventas en línea con sus etiquetas (KIOSCO, KIOSCO_X,
     * VENTA_LINEA, RED_WHATSAPP...). No da permiso de promociones salvo que se pida para clientes que escribieron por
     * WhatsApp a venta en línea.
     */
    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> importContacts(Integer months, boolean optInOnlineWhatsapp) throws BusinessException {
        guard.assertCanEdit();
        LocalDate since = LocalDate.now().minusMonths(months == null || months <= 0 ? 12 : months);
        int kiosk = 0;
        int online = 0;
        for (Map<String, Object> r : jdbc.queryForList("SELECT s.phone, s.customer_name, l.code FROM kiosk_sale s "
                + "LEFT JOIN locations l ON l.id = s.kiosk_location_id WHERE s.phone IS NOT NULL AND s.phone <> '' "
                + "AND s.sale_date >= ? AND COALESCE(s.test_sale, FALSE) = FALSE ORDER BY s.sale_date", since)) {
            String phone = WaPhone.normalize((String) r.get("phone"));
            if (phone == null) {
                continue;
            }
            List<String> tags = new ArrayList<>(List.of(WaStore.CH_KIOSCO));
            if (r.get("code") != null) {
                tags.add("KIOSCO_" + r.get("code"));
            }
            store.upsertContact(phone, WaKioskRemarketingService.cleanName(null, (String) r.get("customer_name")), tags, null, null);
            kiosk++;
        }
        for (Map<String, Object> r : jdbc.queryForList("SELECT phone, customer_name, social_network FROM online_sale "
                + "WHERE phone IS NOT NULL AND phone <> '' AND sale_date >= ? ORDER BY sale_date", since)) {
            String phone = WaPhone.normalize((String) r.get("phone"));
            if (phone == null) {
                continue;
            }
            String network = r.get("social_network") == null ? "" : r.get("social_network").toString().toUpperCase();
            List<String> tags = new ArrayList<>(List.of(WaStore.CH_VENTA_LINEA));
            if (!network.isBlank()) {
                tags.add("RED_" + network);
            }
            boolean optIn = optInOnlineWhatsapp && network.startsWith("WHATSAPP");
            store.upsertContact(phone, WaKioskRemarketingService.cleanName(null, (String) r.get("customer_name")), tags,
                    optIn ? Boolean.TRUE : null, optIn ? "Importado: escribió por WhatsApp a venta en línea" : null);
            online++;
        }
        return Map.of("kioskRows", kiosk, "onlineRows", online);
    }

    // ------------------------------------------------------------------ reglas de venta cruzada y garantías

    public List<Map<String, Object>> rules() throws BusinessException {
        guard.assertCanView();
        return jdbc.queryForList("SELECT r.*, sp.name AS source_product_name, sp.category_id AS source_product_category_id, "
                + "sc.name AS source_category_name, "
                + "tp.name AS target_product_name, tp.code AS target_product_code, tp.sale_price AS target_price, "
                + "tp.audience_category AS target_audience, COALESCE(tp.cincho_for_kids, false) AS target_kids, "
                + "tp.category_id AS target_product_category_id, tc.name AS target_category_name "
                + "FROM wa_cross_sell_rule r LEFT JOIN product sp ON sp.id = r.source_product_id "
                + "LEFT JOIN product_category sc ON sc.id = r.source_category_id "
                + "LEFT JOIN product tp ON tp.id = r.target_product_id "
                + "LEFT JOIN product_category tc ON tc.id = r.target_category_id ORDER BY r.priority, r.id");
    }

    @Transactional(rollbackFor = Exception.class)
    public List<Map<String, Object>> saveRule(Long id, Map<String, Object> body) throws BusinessException {
        guard.assertCanEdit();
        Long target = asLong(body.get("targetProductId"));
        // Sin producto fijo se ofrece la categoría en general (según el público de lo que compró), sin nombrar un estilo.
        Long targetCategory = target != null ? null : asLong(body.get("targetCategoryId"));
        if (target == null && targetCategory == null) {
            throw new BusinessException("Elija qué ofrecer: una categoría o un producto.");
        }
        Long srcProduct = asLong(body.get("sourceProductId"));
        Long srcCategory = srcProduct != null ? null : asLong(body.get("sourceCategoryId"));
        // Público de origen (solo con categoría o cualquier producto). El producto que compró ya trae su público.
        String sourceAudience = srcProduct != null ? null : audienceInput(str(body.get("sourceAudience")));
        String targetAudience = audienceOfProduct(target);
        if (sourceAudience != null && !WaAudience.compatible(sourceAudience, targetAudience)) {
            throw new BusinessException("La regla es para " + WaAudience.label(sourceAudience) + " y el producto a ofrecer es de "
                    + WaAudience.label(targetAudience) + ".");
        }
        String sourceProductAudience = audienceOfProduct(srcProduct);
        if (!WaAudience.compatible(sourceProductAudience, targetAudience)) {
            throw new BusinessException("El producto que compró es de " + WaAudience.label(sourceProductAudience)
                    + " y el que se ofrece es de " + WaAudience.label(targetAudience) + ".");
        }
        Integer delay = body.get("delayDays") == null || str(body.get("delayDays")) == null ? null
                : Integer.valueOf(str(body.get("delayDays")));
        String unit = str(body.get("delayUnit")) == null ? "DIAS" : str(body.get("delayUnit")).toUpperCase(Locale.ROOT);
        boolean byMonthDay = WaKioskRemarketingService.monthDaysOf(unit) != null;
        if (!byMonthDay && !List.of("SEGUNDOS", "MINUTOS", "HORAS", "DIAS").contains(unit)) {
            throw new BusinessException("Unidad de espera inválida.");
        }
        if (delay != null && delay < 0) {
            throw new BusinessException("La espera no puede ser negativa.");
        }
        if (delay == null && !"DIAS".equals(unit) && !byMonthDay) {
            throw new BusinessException("Escriba cuántos " + unit.toLowerCase(Locale.ROOT) + " esperar.");
        }
        Integer priority = body.get("priority") == null || str(body.get("priority")) == null ? 100
                : Integer.valueOf(str(body.get("priority")));
        boolean active = !(body.get("active") instanceof Boolean b) || b;
        String name = str(body.get("name"));
        String offer = str(body.get("offerText"));
        String template = str(body.get("templateName"));
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        if (id == null) {
            jdbc.update("INSERT INTO wa_cross_sell_rule (name, source_category_id, source_product_id, target_product_id, "
                            + "delay_days, delay_unit, offer_text, template_name, active, priority, created_at, updated_at, source_audience, "
                            + "target_category_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    name, srcCategory, srcProduct, target, delay, unit, offer, template, active, priority, now, now, sourceAudience,
                    targetCategory);
        } else {
            jdbc.update("UPDATE wa_cross_sell_rule SET name = ?, source_category_id = ?, source_product_id = ?, "
                            + "target_product_id = ?, delay_days = ?, delay_unit = ?, offer_text = ?, template_name = ?, "
                            + "active = ?, priority = ?, updated_at = ?, source_audience = ?, target_category_id = ? WHERE id = ?",
                    name, srcCategory, srcProduct, target, delay, unit, offer, template, active, priority, now, sourceAudience,
                    targetCategory, id);
        }
        return rules();
    }

    /** «Para quién» de la regla: vacío = cualquiera (null). Solo se aceptan los públicos de la lista. */
    private static String audienceInput(String raw) throws BusinessException {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String v = raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (!WaAudience.RULE_VALUES.contains(v)) {
            throw new BusinessException("Público no válido: usa Dama, Caballero, Niño o Niña.");
        }
        return v;
    }

    /** Público efectivo de un producto (con cincho de niño); null si no hay producto o no está clasificado. */
    private String audienceOfProduct(Long productId) {
        if (productId == null) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT audience_category, COALESCE(cincho_for_kids, false) AS kids "
                + "FROM product WHERE id = ?", productId);
        if (rows.isEmpty()) {
            return null;
        }
        return WaAudience.of((String) rows.get(0).get("audience_category"), Boolean.TRUE.equals(rows.get(0).get("kids")));
    }

    public List<Map<String, Object>> deleteRule(long id) throws BusinessException {
        guard.assertCanEdit();
        jdbc.update("DELETE FROM wa_cross_sell_rule WHERE id = ?", id);
        return rules();
    }

    /** Manda la factura + garantía de una venta ya certificada (p. ej. certificada con el envío apagado). */
    public List<Map<String, Object>> resendWarranty(long id) throws BusinessException {
        guard.assertCanEdit();
        String problem = kioskRemarketing.resendInvoice(id);
        if (problem != null) {
            throw new BusinessException(problem);
        }
        return warranties(null);
    }

    public List<Map<String, Object>> warranties(String search) throws BusinessException {
        guard.assertCanView();
        StringBuilder sql = new StringBuilder("SELECT w.*, l.name AS kiosk_name, (SELECT COUNT(*) FROM wa_code_redemption r "
                + "WHERE r.warranty_id = w.id AND r.reverted_at IS NULL) AS code_uses FROM wa_warranty w "
                + "LEFT JOIN kiosk_sale s ON s.id = w.kiosk_sale_id LEFT JOIN locations l ON l.id = s.kiosk_location_id WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (notBlank(search)) {
            sql.append(" AND (w.phone LIKE ? OR UPPER(COALESCE(w.customer_name,'')) LIKE ? OR w.sale_number LIKE ? "
                    + "OR COALESCE(w.invoice_label,'') LIKE ? OR REPLACE(UPPER(COALESCE(w.code,'')), '-', '') LIKE ?)");
            String s = "%" + search.trim().toUpperCase() + "%";
            String digits = search.replaceAll("\\D", "");
            args.add(digits.length() >= 3 ? "%" + digits + "%" : "-");
            args.add(s);
            args.add(s);
            args.add(s);
            args.add("%" + search.toUpperCase().replaceAll("[^A-Z0-9]", "") + "%");
        }
        sql.append(" ORDER BY w.id DESC LIMIT 500");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    /** Búsquedas para armar reglas (productos y categorías). */
    public List<Map<String, Object>> lookupProducts(String q, Long categoryId) throws BusinessException {
        guard.assertCanView();
        String s = "%" + (q == null ? "" : q.trim().toUpperCase()) + "%";
        String select = "SELECT p.id, p.code, p.name, p.sale_price, p.category_id, p.audience_category, "
                + "COALESCE(p.cincho_for_kids, false) AS cincho_for_kids FROM product p "
                + "WHERE (UPPER(p.name) LIKE ? OR UPPER(p.code) LIKE ?) AND COALESCE(p.sale_price,0) > 0 "
                + "AND COALESCE(UPPER(p.status), 'ACTIVE') NOT IN ('INACTIVE','INACTIVO','INACTIVA','DISCONTINUED','DESCONTINUADO') ";
        if (categoryId != null) {
            // Lista completa de la categoría para el selector de la regla.
            return jdbc.queryForList(select + "AND p.category_id = ? ORDER BY p.name LIMIT 500", s, s, categoryId);
        }
        return jdbc.queryForList(select + "ORDER BY p.name LIMIT 30", s, s);
    }

    public List<Map<String, Object>> lookupCategories() throws BusinessException {
        guard.assertCanView();
        return jdbc.queryForList("SELECT id, code, name FROM product_category ORDER BY name");
    }

    public List<Map<String, Object>> lookupKiosks() throws BusinessException {
        guard.assertCanView();
        return jdbc.queryForList("SELECT id, code, name FROM locations WHERE categoria = 'KIOSKO' ORDER BY name");
    }

    public Map<String, Object> testBot(Map<String, Object> body) throws BusinessException {
        guard.assertCanEdit();
        List<Map<String, String>> conversation = new ArrayList<>();
        if (body.get("conversation") instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m) {
                    conversation.add(Map.of("role", String.valueOf(m.get("role")), "content", String.valueOf(m.get("content"))));
                }
            }
        }
        return chatbot.test(conversation, str(body.get("phone")));
    }

    // ------------------------------------------------------------------ utilidades

    private static void appendContactFilters(StringBuilder sql, List<Object> args, String search, String tag) {
        if (notBlank(search)) {
            String digits = search.replaceAll("\\D", "");
            if (digits.length() >= 3) {
                sql.append(" AND (c.phone LIKE ? OR UPPER(COALESCE(c.name, '')) LIKE ?)");
                args.add("%" + digits + "%");
            } else {
                sql.append(" AND UPPER(COALESCE(c.name, '')) LIKE ?");
            }
            args.add("%" + search.trim().toUpperCase() + "%");
        }
        if (notBlank(tag)) {
            sql.append(" AND c.tags LIKE ?");
            args.add("%," + WaStore.normalizeTag(tag) + ",%");
        }
    }

    private static boolean notBlank(String v) {
        return v != null && !v.isBlank();
    }

    private static Integer intOrNull(Object v) {
        if (v == null || v.toString().isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(v.toString().trim());
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    private static String str(Object v) {
        if (v == null) {
            return null;
        }
        String s = v.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static Long asLong(Object v) {
        if (v instanceof Number n) {
            return n.longValue();
        }
        String s = str(v);
        return s == null ? null : Long.valueOf(s);
    }
}
