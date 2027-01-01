package com.fossiles.fossilescorebackend.application.service.whatsapp;

import lombok.Builder;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Acceso a las tablas wa_* con SQL directo (no hay entidades JPA: ddl-auto=validate y así el módulo no impide
 * arrancar si la migración no se ha corrido).
 * Las etiquetas (tags) de un contacto se guardan como texto ",KIOSCO,VENTA_LINEA," para filtrar con LIKE.
 */
@Repository
@RequiredArgsConstructor
public class WaStore {

    public static final String CH_KIOSCO = "KIOSCO";
    public static final String CH_VENTA_LINEA = "VENTA_LINEA";
    /** Mensajes de Facebook Messenger e Instagram Direct (mismo módulo; phone = «fb:<PSID>» / «ig:<IGSID>»). */
    public static final String CH_MESSENGER = WaSocialClient.MESSENGER;
    public static final String CH_INSTAGRAM = WaSocialClient.INSTAGRAM;

    public static final String P_INVOICE = "FACTURA";
    public static final String P_CROSS_SELL = "REMARKETING";
    public static final String P_BIRTHDAY = "CUMPLE";
    public static final String P_CAMPAIGN = "CAMPANA";
    public static final String P_CHATBOT = "CHATBOT";
    /** Foto enviada por el bot: el enlace público va en template_params (no hay columna aparte) y el pie en body. */
    public static final String T_IMAGE = "IMAGE";
    /** Nota de voz del cliente: el enlace guardado va en template_params y la transcripción (si hubo) en body. */
    public static final String T_AUDIO = "AUDIO";
    /** El cliente llegó desde un anuncio o publicación de Meta: la tarjeta (JSON) va en template_params. */
    public static final String T_AD = "ANUNCIO";
    /** Menú con fotos del chatbot: una imagen generada; template_params guarda su receta (JSON) y body la leyenda. */
    public static final String T_MENU = "MENU";
    /** Catálogo nativo de WhatsApp (product_list); template_params guarda sus productos como receta de menú. */
    public static final String T_CATALOG = "CATALOGO";
    /** Nota interna (no se envía). */
    public static final String S_NOTE = "NOTA";
    public static final String P_MANUAL = "MANUAL";
    /** Lo que una asesora contestó desde la app de WhatsApp Business (eco que manda Meta en coexistencia). */
    public static final String P_ADVISOR_APP = "ASESORA_APP";
    public static final String P_INBOUND = "ENTRANTE";

    private final JdbcTemplate jdbc;

    // ------------------------------------------------------------------ contactos

    /**
     * Crea o actualiza el contacto por teléfono. Nunca quita etiquetas; solo agrega. optIn=true registra el permiso;
     * optIn=null deja el permiso como estaba. Si el cliente pidió BAJA, aquí no se revierte: solo desde Contactos.
     */
    public long upsertContact(String phone, String name, Collection<String> tags, Boolean optIn, String optInSource) {
        Timestamp now = now();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, name, tags FROM wa_contact WHERE phone = ?", phone);
        if (rows.isEmpty()) {
            KeyHolder kh = new GeneratedKeyHolder();
            String tagText = mergeTags("", tags);
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                        "INSERT INTO wa_contact (phone, name, tags, opt_in, opt_in_at, opt_in_source, created_at, updated_at) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", new String[]{"id"});
                ps.setString(1, phone);
                ps.setString(2, blankToNull(name));
                ps.setString(3, tagText);
                ps.setBoolean(4, Boolean.TRUE.equals(optIn));
                ps.setTimestamp(5, Boolean.TRUE.equals(optIn) ? now : null);
                ps.setString(6, Boolean.TRUE.equals(optIn) ? optInSource : null);
                ps.setTimestamp(7, now);
                ps.setTimestamp(8, now);
                return ps;
            }, kh);
            return kh.getKey().longValue();
        }
        Map<String, Object> row = rows.get(0);
        long id = ((Number) row.get("id")).longValue();
        String tagText = mergeTags((String) row.get("tags"), tags);
        String currentName = (String) row.get("name");
        String newName = name != null && !name.isBlank() ? name.trim() : currentName;
        jdbc.update("UPDATE wa_contact SET name = ?, tags = ?, updated_at = ? WHERE id = ?", newName, tagText, now, id);
        if (Boolean.TRUE.equals(optIn)) {
            jdbc.update("UPDATE wa_contact SET opt_in = TRUE, opt_in_at = COALESCE(opt_in_at, ?), "
                    + "opt_in_source = COALESCE(opt_in_source, ?) WHERE id = ? AND opt_out_at IS NULL", now, optInSource, id);
        }
        return id;
    }

    /** Etiquetas que el sistema pone solas a partir del sexo y del mes de cumpleaños (sirven para segmentar campañas). */
    public static final String TAG_HOMBRE = "HOMBRE";
    public static final String TAG_MUJER = "MUJER";
    public static final String TAG_CUMPLE_PREFIX = "CUMPLE_";

    /** HOMBRE / MUJER, o null si viene vacío o con otro valor. */
    public static String normalizeGender(String raw) {
        if (raw == null) {
            return null;
        }
        String g = raw.trim().toUpperCase();
        if (g.equals("HOMBRE") || g.equals("H")) {
            return TAG_HOMBRE;
        }
        return g.equals("MUJER") ? TAG_MUJER : null;
    }

    /** Día válido para ese mes (29 de febrero se acepta), o false si no cuadra. */
    public static boolean validBirthday(Integer day, Integer month) {
        if (day == null || month == null || month < 1 || month > 12 || day < 1) {
            return false;
        }
        return day <= java.time.Month.of(month).maxLength();
    }

    /** Año de nacimiento creíble (de 1900 al año en curso), o false. */
    public static boolean validBirthYear(Integer year) {
        return year != null && year >= 1900 && year <= java.time.Year.now().getValue();
    }

    private volatile boolean birthYearReadyCache;

    /** ¿Ya existe wa_contact.birth_year (script 06)? Sin él el año se ignora y lo demás sigue igual. */
    public boolean birthYearReady() {
        if (birthYearReadyCache) {
            return true;
        }
        try {
            Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE "
                    + "table_name = 'wa_contact' AND column_name = 'birth_year'", Integer.class);
            birthYearReadyCache = n != null && n >= 1;
        } catch (Exception ex) {
            return false;
        }
        return birthYearReadyCache;
    }

    /** Año de nacimiento del contacto, o null si no se sabe (o si falta la columna). */
    public Integer birthYear(long contactId) {
        if (!birthYearReady()) {
            return null;
        }
        List<Integer> rows = jdbc.queryForList("SELECT birth_year FROM wa_contact WHERE id = ?", Integer.class, contactId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * Guarda el año de nacimiento (para saber la edad). {@code overwrite=false} (venta del POS) solo llena el hueco;
     * {@code year == null} con {@code overwrite} lo borra.
     */
    public void setBirthYear(long contactId, Integer year, boolean overwrite) {
        if (!birthYearReady() || (year != null && !validBirthYear(year)) || (year == null && !overwrite)) {
            return;
        }
        jdbc.update("UPDATE wa_contact SET birth_year = ?, updated_at = ? WHERE id = ?"
                + (overwrite ? "" : " AND birth_year IS NULL"), year, now(), contactId);
    }

    /**
     * Guarda sexo y cumpleaños del contacto y deja al día sus etiquetas HOMBRE / MUJER y CUMPLE_MM. Lo que venga null
     * se queda como estaba: una venta sin esos datos no borra lo que ya se sabía del cliente.
     */
    public void setProfile(long contactId, String gender, Integer birthDay, Integer birthMonth) {
        setProfile(contactId, gender, birthDay, birthMonth, true);
    }

    /**
     * @param overwriteBirthday false desde el cobro: el cumpleaños que ya se sabía no se cambia (da descuento, así
     *                          que solo se corrige desde Contactos).
     */
    public void setProfile(long contactId, String gender, Integer birthDay, Integer birthMonth, boolean overwriteBirthday) {
        String g = normalizeGender(gender);
        boolean birthday = validBirthday(birthDay, birthMonth);
        if (g == null && !birthday) {
            return;
        }
        if (g != null) {
            jdbc.update("UPDATE wa_contact SET gender = ?, updated_at = ? WHERE id = ?", g, now(), contactId);
        }
        if (birthday) {
            jdbc.update("UPDATE wa_contact SET birth_day = ?, birth_month = ?, updated_at = ? WHERE id = ?"
                            + (overwriteBirthday ? "" : " AND birth_month IS NULL"),
                    birthDay, birthMonth, now(), contactId);
        }
        syncProfileTags(contactId);
    }

    /** Borra sexo y/o cumpleaños (solo desde la ficha del contacto). */
    public void clearProfile(long contactId, boolean gender, boolean birthday) {
        if (gender) {
            jdbc.update("UPDATE wa_contact SET gender = NULL, updated_at = ? WHERE id = ?", now(), contactId);
        }
        if (birthday) {
            jdbc.update("UPDATE wa_contact SET birth_day = NULL, birth_month = NULL, updated_at = ? WHERE id = ?", now(), contactId);
            setBirthYear(contactId, null, true);
        }
        syncProfileTags(contactId);
    }

    /** Las etiquetas de sexo y cumpleaños siempre salen de las columnas, aunque alguien las edite a mano. */
    public void syncProfileTags(long contactId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT tags, gender, birth_month FROM wa_contact WHERE id = ?", contactId);
        if (rows.isEmpty()) {
            return;
        }
        Map<String, Object> row = rows.get(0);
        Set<String> set = parseTags((String) row.get("tags"));
        set.removeIf(t -> t.equals(TAG_HOMBRE) || t.equals(TAG_MUJER) || t.matches(TAG_CUMPLE_PREFIX + "\\d{2}"));
        if (row.get("gender") != null) {
            set.add(row.get("gender").toString());
        }
        if (row.get("birth_month") != null) {
            set.add(String.format("%s%02d", TAG_CUMPLE_PREFIX, ((Number) row.get("birth_month")).intValue()));
        }
        jdbc.update("UPDATE wa_contact SET tags = ? WHERE id = ?", mergeTags("", set), contactId);
    }

    public void addTags(long contactId, Collection<String> tags) {
        String current = jdbc.queryForObject("SELECT tags FROM wa_contact WHERE id = ?", String.class, contactId);
        jdbc.update("UPDATE wa_contact SET tags = ?, updated_at = ? WHERE id = ?", mergeTags(current, tags), now(), contactId);
    }

    public void setTags(long contactId, Collection<String> tags) {
        jdbc.update("UPDATE wa_contact SET tags = ?, updated_at = ? WHERE id = ?", mergeTags("", tags), now(), contactId);
    }

    public void removeTag(long contactId, String tag) {
        String current = jdbc.queryForObject("SELECT tags FROM wa_contact WHERE id = ?", String.class, contactId);
        Set<String> set = parseTags(current);
        set.remove(normalizeTag(tag));
        jdbc.update("UPDATE wa_contact SET tags = ?, updated_at = ? WHERE id = ?", mergeTags("", set), now(), contactId);
    }

    public void optOut(long contactId) {
        jdbc.update("UPDATE wa_contact SET opt_in = FALSE, opt_out_at = ?, updated_at = ? WHERE id = ?", now(), now(), contactId);
        jdbc.update("UPDATE wa_message SET status = 'CANCELADO', error = 'El cliente pidió no recibir mensajes' "
                + "WHERE contact_id = ? AND status = 'EN_COLA' AND purpose IN (?, ?)", contactId, P_CROSS_SELL, P_CAMPAIGN);
    }

    /**
     * Bloquea (o desbloquea) un contacto en el sistema. Bloqueado: el bot no le contesta, no le sale nada de la cola ni
     * de campañas y deja de esperar asesor.
     */
    public void setBlocked(long contactId, boolean blocked) {
        if (!blocked) {
            jdbc.update("UPDATE wa_contact SET blocked_at = NULL, updated_at = ? WHERE id = ?", now(), contactId);
            return;
        }
        jdbc.update("UPDATE wa_contact SET blocked_at = ?, updated_at = ? WHERE id = ?", now(), now(), contactId);
        jdbc.update("UPDATE wa_message SET status = 'CANCELADO', error = 'Contacto bloqueado' "
                + "WHERE contact_id = ? AND status = 'EN_COLA'", contactId);
        jdbc.update("UPDATE wa_message SET bot_state = 'OMITIDO' WHERE contact_id = ? AND direction = 'IN' "
                + "AND bot_state IN ('PENDIENTE', 'PROCESANDO')", contactId);
        removeTag(contactId, "REQUIERE_ASESOR");
    }

    public boolean isBlocked(String phone) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM wa_contact WHERE phone = ? AND blocked_at IS NOT NULL",
                Integer.class, phone);
        return n != null && n > 0;
    }

    /** Pausa indefinida (o la quita). Reanudar también borra la pausa con hora que dejó una asesora. */
    public void setBotPaused(long contactId, boolean paused) {
        if (paused) {
            jdbc.update("UPDATE wa_contact SET bot_paused = TRUE, updated_at = ? WHERE id = ?", now(), contactId);
        } else {
            jdbc.update("UPDATE wa_contact SET bot_paused = FALSE, bot_paused_until = NULL, updated_at = ? WHERE id = ?",
                    now(), contactId);
        }
    }

    /**
     * Una asesora tomó el chat: el bot se calla hasta {@code until} (nunca acorta una pausa más larga) y suelta lo que
     * tenía pendiente de contestar, para no responder encima de ella.
     */
    public void pauseBotUntil(long contactId, LocalDateTime until) {
        Timestamp ts = Timestamp.valueOf(until);
        jdbc.update("UPDATE wa_contact SET bot_paused_until = GREATEST(COALESCE(bot_paused_until, ?), ?), updated_at = ? "
                + "WHERE id = ?", ts, ts, now(), contactId);
        jdbc.update("UPDATE wa_message SET bot_state = 'ASESOR' WHERE contact_id = ? AND direction = 'IN' "
                + "AND bot_state IN ('PENDIENTE', 'PROCESANDO')", contactId);
    }

    /** ¿El bot está callado en este chat (pausa indefinida o una asesora contestó hace poco)? */
    public static boolean botPaused(Map<String, Object> contact) {
        if (contact == null) {
            return false;
        }
        if (Boolean.TRUE.equals(contact.get("bot_paused"))) {
            return true;
        }
        Object until = contact.get("bot_paused_until");
        return until instanceof Timestamp t && t.toLocalDateTime().isAfter(LocalDateTime.now());
    }

    public boolean outboundExists(String metaId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM wa_message WHERE meta_message_id = ? AND direction = 'OUT'",
                Integer.class, metaId);
        return count != null && count > 0;
    }

    /** Mensaje que la asesora mandó desde la app (ya salió por WhatsApp: se guarda como enviado). */
    public void insertAdvisorEcho(long contactId, String phone, String channel, String body, String metaId) {
        insertAdvisorEcho(contactId, phone, channel, body, metaId, null);
    }

    /** Igual, con la foto que mandó (enlace ya guardado) si era una imagen. */
    public void insertAdvisorEcho(long contactId, String phone, String channel, String body, String metaId, String mediaUrl) {
        jdbc.update("INSERT INTO wa_message (contact_id, phone, direction, channel, purpose, msg_type, template_params, body, "
                + "status, meta_message_id, sent_at, scheduled_at, created_at, attempts) "
                + "VALUES (?, ?, 'OUT', ?, ?, ?, ?, ?, 'ENVIADO', ?, ?, ?, ?, 1)",
                contactId, phone, channel, P_ADVISOR_APP, mediaUrl == null ? "TEXT" : T_IMAGE, mediaUrl, body, metaId,
                now(), now(), now());
    }

    /** Marca el contacto como de Messenger / Instagram con su id de esa red. */
    public void setPlatform(long contactId, String platform, String userId) {
        jdbc.update("UPDATE wa_contact SET platform = ?, platform_user_id = ? WHERE id = ? "
                + "AND (platform IS DISTINCT FROM ? OR platform_user_id IS DISTINCT FROM ?)", platform, userId, contactId, platform, userId);
    }

    /** Celular que dio en el chat un cliente de Messenger / Instagram (liga sus pedidos y ventas). */
    public void setCustomerPhone(long contactId, String phone) {
        if (phone != null) {
            jdbc.update("UPDATE wa_contact SET customer_phone = ?, updated_at = ? WHERE id = ? AND platform <> 'WHATSAPP'",
                    phone, now(), contactId);
        }
    }

    /** ¿Ya hay un mensaje nuestro a este contacto con ese texto (reciente)? Sirve para reconocer ecos de lo que mandó el sistema. */
    public boolean recentOutboundContains(long contactId, String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM wa_message WHERE contact_id = ? AND direction = 'OUT' "
                + "AND created_at >= ? AND STRPOS(COALESCE(body, ''), ?) > 0", Integer.class, contactId,
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(15)), text.trim());
        return n != null && n > 0;
    }

    /** Messenger avisa «leído hasta» (watermark): todo lo enviado antes queda LEIDO. */
    public void markReadUntil(String phone, Timestamp until) {
        jdbc.update("UPDATE wa_message SET status = 'LEIDO' WHERE phone = ? AND direction = 'OUT' "
                + "AND status IN ('ENVIADO','ENTREGADO') AND COALESCE(sent_at, created_at) <= ?", phone, until);
    }

    public void touchInbound(long contactId, String channel) {
        // Si el cliente vuelve a escribir, sí tiene WhatsApp: se quita la marca de «no recibe WhatsApp».
        jdbc.update("UPDATE wa_contact SET last_inbound_at = ?, last_channel = ?, updated_at = ?, "
                + "tags = CASE WHEN REPLACE(COALESCE(tags, ''), ',NO_WHATSAPP,', ',') = ',' THEN '' "
                + "ELSE REPLACE(COALESCE(tags, ''), ',NO_WHATSAPP,', ',') END WHERE id = ?",
                now(), channel, now(), contactId);
    }

    public Map<String, Object> contact(long contactId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM wa_contact WHERE id = ?", contactId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ------------------------------------------------------------------ mensajes

    @Builder
    public record Draft(Long contactId, String phone, String channel, String purpose, String msgType,
                        String templateName, String templateLang, String templateParams, String body,
                        String sourceType, Long sourceId, Long campaignId, LocalDateTime scheduledAt, Long createdBy) {
    }

    public long enqueue(Draft d) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO wa_message (contact_id, phone, direction, channel, purpose, msg_type, template_name, "
                            + "template_lang, template_params, body, status, source_type, source_id, campaign_id, "
                            + "scheduled_at, created_by, created_at) "
                            + "VALUES (?, ?, 'OUT', ?, ?, ?, ?, ?, ?, ?, 'EN_COLA', ?, ?, ?, ?, ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            int i = 1;
            setLong(ps, i++, d.contactId());
            ps.setString(i++, d.phone());
            ps.setString(i++, d.channel());
            ps.setString(i++, d.purpose());
            ps.setString(i++, d.msgType());
            ps.setString(i++, d.templateName());
            ps.setString(i++, d.templateLang());
            ps.setString(i++, d.templateParams());
            ps.setString(i++, d.body());
            ps.setString(i++, d.sourceType());
            setLong(ps, i++, d.sourceId());
            setLong(ps, i++, d.campaignId());
            ps.setTimestamp(i++, Timestamp.valueOf(d.scheduledAt() != null ? d.scheduledAt() : LocalDateTime.now()));
            setLong(ps, i++, d.createdBy());
            ps.setTimestamp(i, now());
            return ps;
        }, kh);
        Map<String, Object> keys = kh.getKeys();
        Object id = keys != null ? keys.get("id") : null;
        return id instanceof Number n ? n.longValue() : 0L;
    }

    public boolean existsForSource(String sourceType, long sourceId, String purpose) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM wa_message WHERE source_type = ? AND source_id = ? "
                + "AND purpose = ? AND status <> 'CANCELADO'", Integer.class, sourceType, sourceId, purpose);
        return count != null && count > 0;
    }

    public void cancelForSource(String sourceType, long sourceId, String reason) {
        jdbc.update("UPDATE wa_message SET status = 'CANCELADO', error = ? WHERE source_type = ? AND source_id = ? "
                + "AND status = 'EN_COLA'", reason, sourceType, sourceId);
    }

    /** Toma mensajes vencidos para enviar; SKIP LOCKED evita que dos instancias manden el mismo. */
    public List<Map<String, Object>> lockDue(int limit) {
        return jdbc.queryForList("SELECT * FROM wa_message WHERE direction = 'OUT' AND status = 'EN_COLA' "
                + "AND scheduled_at <= ? ORDER BY scheduled_at, id LIMIT ? FOR UPDATE SKIP LOCKED", now(), limit);
    }

    public void markSent(long id, String metaId) {
        jdbc.update("UPDATE wa_message SET status = 'ENVIADO', meta_message_id = ?, sent_at = ?, error = NULL, "
                + "attempts = attempts + 1 WHERE id = ?", metaId, now(), id);
    }

    public void markFailed(long id, String error) {
        jdbc.update("UPDATE wa_message SET status = 'FALLIDO', error = ?, attempts = attempts + 1 WHERE id = ?", trim(error), id);
    }

    public void markSkipped(long id, String reason) {
        jdbc.update("UPDATE wa_message SET status = 'OMITIDO', error = ? WHERE id = ?", trim(reason), id);
    }

    /** Vuelve a encolar un fallido. Devuelve 0 si no se pudo (no existe, no está fallido o Meta no lo entregará nunca). */
    public int requeue(long id) {
        return jdbc.update("UPDATE wa_message SET status = 'EN_COLA', error = NULL, scheduled_at = ? WHERE id = ? "
                + "AND status IN ('FALLIDO', 'OMITIDO') AND COALESCE(error, '') NOT LIKE ? "
                // fallidos de antes de la marca: el texto de Meta basta para reconocer el experimento
                + "AND COALESCE(error, '') NOT ILIKE '%part of an experiment%'",
                now(), id, "%" + WaMetaErrors.NO_RETRY + "%");
    }

    /** Agrega una etiqueta al contacto sin tocar las demás. */
    public void addTag(long contactId, String tag) {
        String current = jdbc.queryForObject("SELECT tags FROM wa_contact WHERE id = ?", String.class, contactId);
        jdbc.update("UPDATE wa_contact SET tags = ?, updated_at = ? WHERE id = ?", mergeTags(current, java.util.List.of(tag)), now(), contactId);
    }

    /** Adelanta un mensaje programado (p. ej. la oferta «combina con» de dentro de 7 días) para que salga ya. */
    public boolean bringForward(long id) {
        return jdbc.update("UPDATE wa_message SET scheduled_at = ? WHERE id = ? AND direction = 'OUT' AND status = 'EN_COLA'",
                now(), id) > 0;
    }

    public void cancel(long id) {
        jdbc.update("UPDATE wa_message SET status = 'CANCELADO', error = 'Cancelado desde el sistema' WHERE id = ? "
                + "AND status = 'EN_COLA'", id);
    }

    /** Estados que llegan por webhook: sent / delivered / read / failed. Nunca retrocede de LEIDO a ENTREGADO. */
    public void updateStatusByMetaId(String metaId, String metaStatus, String error) {
        String status = switch (metaStatus == null ? "" : metaStatus.toLowerCase(Locale.ROOT)) {
            case "delivered" -> "ENTREGADO";
            case "read" -> "LEIDO";
            case "failed" -> "FALLIDO";
            default -> null;
        };
        if (status == null) {
            return;
        }
        if ("ENTREGADO".equals(status)) {
            jdbc.update("UPDATE wa_message SET status = ? WHERE meta_message_id = ? AND status = 'ENVIADO'", status, metaId);
        } else if ("LEIDO".equals(status)) {
            jdbc.update("UPDATE wa_message SET status = ? WHERE meta_message_id = ? AND status IN ('ENVIADO','ENTREGADO')",
                    status, metaId);
        } else {
            jdbc.update("UPDATE wa_message SET status = ?, error = ? WHERE meta_message_id = ?", status,
                    trim(WaMetaErrors.forStorage(error)), metaId);
            if (WaMetaErrors.undeliverable(error)) {
                for (Long contactId : jdbc.queryForList("SELECT DISTINCT contact_id FROM wa_message "
                        + "WHERE meta_message_id = ? AND direction = 'OUT' AND contact_id IS NOT NULL", Long.class, metaId)) {
                    addTag(contactId, WaMetaErrors.TAG_NO_WHATSAPP);
                }
            }
        }
    }

    public boolean inboundExists(String metaId) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM wa_message WHERE meta_message_id = ? AND direction = 'IN'",
                Integer.class, metaId);
        return count != null && count > 0;
    }

    /**
     * Guarda un mensaje del cliente. botState PENDIENTE = el chatbot debe responderlo. Devuelve 0 si ese mensaje de Meta
     * ya estaba guardado (llegó dos veces al mismo tiempo): el índice único uq_wa_message_inbound_meta lo impide.
     */
    public long insertInbound(long contactId, String phone, String channel, String body, String metaId, String botState) {
        return insertInbound(contactId, phone, channel, body, metaId, botState, (String) null);
    }

    /** Igual, con la foto del cliente (enlace ya guardado): queda como msg_type IMAGE con el enlace en template_params. */
    public long insertInbound(long contactId, String phone, String channel, String body, String metaId, String botState,
                              String mediaUrl) {
        return insertInbound(contactId, phone, channel, body, metaId, botState, mediaUrl, T_IMAGE);
    }

    /** Igual; mediaType dice qué es el adjunto: {@link #T_IMAGE} o {@link #T_AUDIO}. */
    public long insertInbound(long contactId, String phone, String channel, String body, String metaId, String botState,
                              String mediaUrl, String mediaType) {
        String type = mediaUrl == null ? "TEXT" : T_AUDIO.equals(mediaType) ? T_AUDIO : T_IMAGE;
        try {
            return insertInbound(contactId, phone, channel, body, metaId, botState, mediaUrl, type,
                    " ON CONFLICT (meta_message_id) WHERE direction = 'IN' DO NOTHING");
        } catch (org.springframework.jdbc.BadSqlGrammarException ex) {
            // Base sin el índice único (script 01 viejo): se guarda como antes, con la revisión previa por COUNT.
            return insertInbound(contactId, phone, channel, body, metaId, botState, mediaUrl, type, "");
        }
    }

    private long insertInbound(long contactId, String phone, String channel, String body, String metaId, String botState,
                               String mediaUrl, String msgType, String onConflict) {
        KeyHolder kh = new GeneratedKeyHolder();
        int rows = jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO wa_message (contact_id, phone, direction, channel, purpose, msg_type, template_params, body, "
                            + "status, meta_message_id, bot_state, scheduled_at, created_at) "
                            + "VALUES (?, ?, 'IN', ?, ?, ?, ?, ?, 'RECIBIDO', ?, ?, ?, ?)" + onConflict,
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, contactId);
            ps.setString(2, phone);
            ps.setString(3, channel);
            ps.setString(4, P_INBOUND);
            ps.setString(5, msgType);
            ps.setString(6, mediaUrl);
            ps.setString(7, body);
            ps.setString(8, metaId);
            ps.setString(9, botState);
            ps.setTimestamp(10, now());
            ps.setTimestamp(11, now());
            return ps;
        }, kh);
        if (rows == 0) {
            return 0L;
        }
        Map<String, Object> keys = kh.getKeys();
        Object id = keys != null ? keys.get("id") : null;
        return id instanceof Number n ? n.longValue() : 0L;
    }

    /** Tarjeta del anuncio del que llegó el cliente; va justo antes de su mensaje y el bot no la contesta por sí sola. */
    public void insertInboundAd(long contactId, String phone, String channel, String body, String cardJson) {
        jdbc.update("INSERT INTO wa_message (contact_id, phone, direction, channel, purpose, msg_type, template_params, body, "
                        + "status, scheduled_at, created_at) VALUES (?, ?, 'IN', ?, ?, ?, ?, ?, 'RECIBIDO', ?, ?)",
                contactId, phone, channel, P_INBOUND, T_AD, cardJson, body, now(), now());
    }

    public void setBotState(long contactId, String fromState, String toState) {
        jdbc.update("UPDATE wa_message SET bot_state = ? WHERE contact_id = ? AND direction = 'IN' AND bot_state = ?",
                toState, contactId, fromState);
    }

    /** Últimos N mensajes de texto (entrada y salida) del contacto, del más viejo al más nuevo. */
    public List<Map<String, Object>> recentThread(long contactId, int limit) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT direction, body, purpose, msg_type, template_params, created_at FROM wa_message "
                + "WHERE contact_id = ? AND (body IS NOT NULL OR msg_type = 'IMAGE') AND status NOT IN ('CANCELADO','OMITIDO') "
                + "ORDER BY created_at DESC, id DESC LIMIT ?", contactId, limit);
        List<Map<String, Object>> ordered = new ArrayList<>(rows);
        java.util.Collections.reverse(ordered);
        return ordered;
    }

    /** Registra un mensaje de salida ya enviado (respuesta del bot o de un asesor). */
    public long insertSentText(long contactId, String phone, String channel, String purpose, String body,
                               String metaId, String error, Long userId) {
        long id = enqueue(Draft.builder().contactId(contactId).phone(phone).channel(channel).purpose(purpose)
                .msgType("TEXT").body(body).createdBy(userId).build());
        if (metaId != null) {
            markSent(id, metaId);
        } else {
            markFailed(id, error);
        }
        return id;
    }

    /**
     * Nota interna en la conversación (p. ej. el pedido que tomó el bot). Estado NOTA: el despachador solo envía EN_COLA
     * y reintentar solo toma FALLIDO/OMITIDO, así que nunca sale por WhatsApp; la ven el asesor y la IA en el historial.
     */
    public void insertNote(long contactId, String phone, String channel, String purpose, String body) {
        jdbc.update("INSERT INTO wa_message (contact_id, phone, direction, channel, purpose, msg_type, body, status, created_at) "
                + "VALUES (?, ?, 'OUT', ?, ?, 'NOTE', ?, '" + S_NOTE + "', ?)", contactId, phone, channel, purpose, body, now());
    }

    /** Menú con fotos (T_MENU) o catálogo nativo (T_CATALOG) ya enviado. */
    public long insertSentMenu(String msgType, long contactId, String phone, String channel, String purpose, String caption,
                               String specJson, String metaId, String error) {
        long id = enqueue(Draft.builder().contactId(contactId).phone(phone).channel(channel).purpose(purpose)
                .msgType(msgType).templateParams(specJson).body(caption == null ? "" : caption).build());
        if (metaId != null) {
            markSent(id, metaId);
        } else {
            markFailed(id, error);
        }
        return id;
    }

    public long insertSentImage(long contactId, String phone, String channel, String purpose, String link, String caption,
                                String metaId, String error) {
        return insertSentImage(contactId, phone, channel, purpose, link, caption, metaId, error, null);
    }

    public long insertSentImage(long contactId, String phone, String channel, String purpose, String link, String caption,
                                String metaId, String error, Long userId) {
        long id = enqueue(Draft.builder().contactId(contactId).phone(phone).channel(channel).purpose(purpose)
                .msgType(T_IMAGE).templateParams(link).body(caption).createdBy(userId).build());
        if (metaId != null) {
            markSent(id, metaId);
        } else {
            markFailed(id, error);
        }
        return id;
    }

    // ------------------------------------------------------------------ utilidades

    public static String normalizeTag(String tag) {
        if (tag == null) {
            return "";
        }
        return tag.trim().toUpperCase(Locale.ROOT).replace(",", " ").replaceAll("\\s+", "_");
    }

    /** El asesor eligió que el bot atienda este chat: contesta ahí aunque esté en «solo números de prueba». */
    public static final String TAG_BOT_CHAT = "BOT_ATIENDE";

    public static boolean hasTag(Map<String, Object> contact, String tag) {
        return contact != null && contact.get("tags") != null && parseTags(String.valueOf(contact.get("tags"))).contains(tag);
    }

    public static Set<String> parseTags(String text) {
        Set<String> set = new LinkedHashSet<>();
        if (text == null) {
            return set;
        }
        for (String t : text.split(",")) {
            String n = normalizeTag(t);
            if (!n.isEmpty()) {
                set.add(n);
            }
        }
        return set;
    }

    static String mergeTags(String current, Collection<String> add) {
        Set<String> set = parseTags(current);
        if (add != null) {
            for (String t : add) {
                String n = normalizeTag(t);
                if (!n.isEmpty()) {
                    set.add(n);
                }
            }
        }
        return set.isEmpty() ? "" : "," + String.join(",", set) + ",";
    }

    private static void setLong(PreparedStatement ps, int idx, Long value) throws java.sql.SQLException {
        if (value == null) {
            ps.setNull(idx, java.sql.Types.BIGINT);
        } else {
            ps.setLong(idx, value);
        }
    }

    private static Timestamp now() {
        return Timestamp.valueOf(LocalDateTime.now());
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    private static String trim(String v) {
        if (v == null) {
            return null;
        }
        return v.length() > 2000 ? v.substring(0, 2000) : v;
    }
}
