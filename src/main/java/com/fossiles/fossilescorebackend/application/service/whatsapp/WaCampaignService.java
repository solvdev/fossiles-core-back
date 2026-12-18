package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Campañas de WhatsApp (pensadas para venta en línea, sirven también para kioscos).
 * Segmentan por etiquetas del contacto (ANY = tiene alguna, ALL = tiene todas) y solo a contactos con permiso.
 * Cada campaña puede llevar un «contexto para el bot»: cuando el cliente responde, el chatbot lo usa para contestar
 * sobre la promoción (precio, vigencia, condiciones).
 */
@Service
@RequiredArgsConstructor
public class WaCampaignService {

    private final JdbcTemplate jdbc;
    private final WaStore store;
    private final ObjectMapper objectMapper;

    public List<Map<String, Object>> list() {
        return jdbc.queryForList("SELECT c.*, "
                + "(SELECT COUNT(*) FROM wa_message m WHERE m.campaign_id = c.id) AS total_messages, "
                + "(SELECT COUNT(*) FROM wa_message m WHERE m.campaign_id = c.id AND m.status IN ('ENVIADO','ENTREGADO','LEIDO')) AS sent, "
                + "(SELECT COUNT(*) FROM wa_message m WHERE m.campaign_id = c.id AND m.status IN ('ENTREGADO','LEIDO')) AS delivered, "
                + "(SELECT COUNT(*) FROM wa_message m WHERE m.campaign_id = c.id AND m.status = 'LEIDO') AS read_count, "
                + "(SELECT COUNT(*) FROM wa_message m WHERE m.campaign_id = c.id AND m.status IN ('FALLIDO','OMITIDO')) AS failed, "
                + "(SELECT COUNT(DISTINCT i.contact_id) FROM wa_message i WHERE i.direction = 'IN' "
                + "   AND i.contact_id IN (SELECT m.contact_id FROM wa_message m WHERE m.campaign_id = c.id) "
                + "   AND i.created_at >= COALESCE(c.launched_at, c.created_at)) AS replied "
                + "FROM wa_campaign c ORDER BY c.id DESC");
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> save(Long id, Map<String, Object> body, Long userId) throws BusinessException {
        String name = str(body.get("name"));
        if (name == null) {
            throw new BusinessException("La campaña necesita un nombre.");
        }
        String channel = upper(str(body.get("channel")), WaStore.CH_VENTA_LINEA);
        if (!Set.of(WaStore.CH_VENTA_LINEA, WaStore.CH_KIOSCO).contains(channel)) {
            throw new BusinessException("Canal inválido.");
        }
        String mode = upper(str(body.get("segmentMode")), "ANY");
        String tags = WaStore.mergeTags("", splitTags(str(body.get("segmentTags"))));
        String template = str(body.get("templateName"));
        String lang = str(body.get("templateLang"));
        String params = toJsonList(body.get("templateParams"));
        String preview = str(body.get("previewText"));
        String botContext = str(body.get("botContext"));
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        if (id == null) {
            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("INSERT INTO wa_campaign (name, channel, segment_tags, "
                        + "segment_mode, template_name, template_lang, template_params, preview_text, bot_context, status, "
                        + "created_by, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?, 'BORRADOR', ?,?,?)", new String[]{"id"});
                ps.setString(1, name);
                ps.setString(2, channel);
                ps.setString(3, tags);
                ps.setString(4, mode);
                ps.setString(5, template);
                ps.setString(6, lang == null ? "es" : lang);
                ps.setString(7, params);
                ps.setString(8, preview);
                ps.setString(9, botContext);
                if (userId == null) {
                    ps.setNull(10, java.sql.Types.BIGINT);
                } else {
                    ps.setLong(10, userId);
                }
                ps.setTimestamp(11, now);
                ps.setTimestamp(12, now);
                return ps;
            }, kh);
            return get(kh.getKey().longValue());
        }
        Map<String, Object> current = get(id);
        if (!Set.of("BORRADOR", "PROGRAMADA").contains(String.valueOf(current.get("status")))) {
            // Ya enviada: solo se puede ajustar el contexto del bot (para responder mejor a quienes contesten).
            jdbc.update("UPDATE wa_campaign SET bot_context = ?, updated_at = ? WHERE id = ?", botContext, now, id);
            return get(id);
        }
        jdbc.update("UPDATE wa_campaign SET name = ?, channel = ?, segment_tags = ?, segment_mode = ?, template_name = ?, "
                        + "template_lang = ?, template_params = ?, preview_text = ?, bot_context = ?, updated_at = ? WHERE id = ?",
                name, channel, tags, mode, template, lang == null ? "es" : lang, params, preview, botContext, now, id);
        return get(id);
    }

    public Map<String, Object> get(long id) throws BusinessException {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM wa_campaign WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException("Campaña no encontrada.");
        }
        return rows.get(0);
    }

    /** Cuántos contactos con permiso cumplen el segmento (para mostrar antes de enviar). */
    public Map<String, Object> audience(String segmentTags, String segmentMode) {
        List<String> tags = new ArrayList<>(WaStore.parseTags(WaStore.mergeTags("", splitTags(segmentTags))));
        String where = segmentWhere(tags, upper(segmentMode, "ANY"));
        List<Object> args = new ArrayList<>();
        for (String t : tags) {
            args.add("%," + t + ",%");
        }
        String onlyWhatsApp = " AND phone NOT LIKE 'fb:%' AND phone NOT LIKE 'ig:%'";
        Integer withOptIn = jdbc.queryForObject("SELECT COUNT(*) FROM wa_contact WHERE opt_in = TRUE AND opt_out_at IS NULL AND blocked_at IS NULL"
                + onlyWhatsApp + where, Integer.class, args.toArray());
        Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM wa_contact WHERE 1=1" + onlyWhatsApp + where, Integer.class, args.toArray());
        return Map.of("withOptIn", withOptIn == null ? 0 : withOptIn, "total", total == null ? 0 : total);
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> schedule(long id, LocalDateTime when) throws BusinessException {
        Map<String, Object> c = get(id);
        assertDraft(c);
        validateForSend(c);
        jdbc.update("UPDATE wa_campaign SET status = 'PROGRAMADA', scheduled_at = ?, updated_at = ? WHERE id = ?",
                Timestamp.valueOf(when == null ? LocalDateTime.now() : when), Timestamp.valueOf(LocalDateTime.now()), id);
        return get(id);
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> launchNow(long id, Long userId) throws BusinessException {
        Map<String, Object> c = get(id);
        assertDraft(c);
        validateForSend(c);
        expand(c, userId);
        return get(id);
    }

    @Transactional(rollbackFor = Exception.class)
    public Map<String, Object> cancel(long id) throws BusinessException {
        get(id);
        jdbc.update("UPDATE wa_message SET status = 'CANCELADO', error = 'Campaña cancelada' WHERE campaign_id = ? "
                + "AND status = 'EN_COLA'", id);
        jdbc.update("UPDATE wa_campaign SET status = 'CANCELADA', updated_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now()), id);
        return get(id);
    }

    /** Lo llama la cola cada 30 s. */
    @Transactional(rollbackFor = Exception.class)
    public void launchDueCampaigns() {
        List<Map<String, Object>> due = jdbc.queryForList("SELECT * FROM wa_campaign WHERE status = 'PROGRAMADA' "
                + "AND scheduled_at <= ? FOR UPDATE SKIP LOCKED", Timestamp.valueOf(LocalDateTime.now()));
        for (Map<String, Object> c : due) {
            expand(c, null);
        }
    }

    /** Convierte la campaña en un mensaje EN_COLA por contacto y etiqueta a cada contacto con CAMPANA_<id>. */
    private void expand(Map<String, Object> c, Long userId) {
        long id = ((Number) c.get("id")).longValue();
        List<String> tags = new ArrayList<>(WaStore.parseTags((String) c.get("segment_tags")));
        String where = segmentWhere(tags, upper((String) c.get("segment_mode"), "ANY"));
        List<Object> args = new ArrayList<>();
        for (String t : tags) {
            args.add("%," + t + ",%");
        }
        List<Map<String, Object>> contacts = jdbc.queryForList("SELECT id, phone, name FROM wa_contact "
                + "WHERE opt_in = TRUE AND opt_out_at IS NULL AND blocked_at IS NULL AND phone NOT LIKE 'fb:%' AND phone NOT LIKE 'ig:%'" + where
                + " ORDER BY id", args.toArray());
        List<String> params = parseList((String) c.get("template_params"));
        for (Map<String, Object> contact : contacts) {
            long contactId = ((Number) contact.get("id")).longValue();
            String first = WaKioskRemarketingService.firstName((String) contact.get("name"));
            List<String> resolved = new ArrayList<>();
            for (String p : params) {
                resolved.add(p.replace("{nombre}", first));
            }
            String preview = c.get("preview_text") == null ? null : c.get("preview_text").toString().replace("{nombre}", first);
            store.enqueue(WaStore.Draft.builder()
                    .contactId(contactId).phone((String) contact.get("phone"))
                    .channel((String) c.get("channel")).purpose(WaStore.P_CAMPAIGN).msgType("TEMPLATE")
                    .templateName((String) c.get("template_name")).templateLang((String) c.get("template_lang"))
                    .templateParams(toJsonList(resolved)).body(preview)
                    .sourceType("CAMPAIGN").sourceId(id).campaignId(id).createdBy(userId)
                    .build());
            store.addTags(contactId, List.of("CAMPANA_" + id));
        }
        jdbc.update("UPDATE wa_campaign SET status = 'ENVIADA', launched_at = ?, total_recipients = ?, updated_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now()), contacts.size(), Timestamp.valueOf(LocalDateTime.now()), id);
    }

    private static String segmentWhere(List<String> tags, String mode) {
        if (tags.isEmpty()) {
            return "";
        }
        String joiner = "ALL".equals(mode) ? " AND " : " OR ";
        StringBuilder sb = new StringBuilder(" AND (");
        for (int i = 0; i < tags.size(); i++) {
            if (i > 0) {
                sb.append(joiner);
            }
            sb.append("tags LIKE ?");
        }
        return sb.append(")").toString();
    }

    private static void assertDraft(Map<String, Object> c) throws BusinessException {
        if (!Set.of("BORRADOR", "PROGRAMADA").contains(String.valueOf(c.get("status")))) {
            throw new BusinessException("La campaña ya fue enviada o cancelada.");
        }
    }

    private static void validateForSend(Map<String, Object> c) throws BusinessException {
        if (c.get("template_name") == null || c.get("template_name").toString().isBlank()) {
            throw new BusinessException("Indique la plantilla aprobada en Meta: las campañas solo pueden salir con plantilla.");
        }
    }

    private List<String> parseList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return List.of(objectMapper.readValue(json, String[].class));
        } catch (Exception ex) {
            return List.of();
        }
    }

    private String toJsonList(Object value) {
        List<String> list = new ArrayList<>();
        if (value instanceof List<?> l) {
            for (Object o : l) {
                if (o != null && !o.toString().isBlank()) {
                    list.add(o.toString().trim());
                }
            }
        } else if (value != null) {
            for (String line : value.toString().split("\\r?\\n")) {
                if (!line.isBlank()) {
                    list.add(line.trim());
                }
            }
        }
        try {
            return objectMapper.writeValueAsString(list);
        } catch (Exception ex) {
            return "[]";
        }
    }

    static List<String> splitTags(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        for (String t : text.split("[,;]")) {
            if (!t.isBlank()) {
                out.add(t.trim());
            }
        }
        return out;
    }

    private static String str(Object value) {
        if (value == null) {
            return null;
        }
        String s = value.toString().trim();
        return s.isEmpty() ? null : s;
    }

    private static String upper(String value, String fallback) {
        return value == null ? fallback : value.trim().toUpperCase(Locale.ROOT);
    }
}
