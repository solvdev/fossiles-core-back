package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Temas de información de la tienda que el bot usa además de las herramientas: guía de tallas, términos y condiciones,
 * cuentas para depósito, etc. Cada tema tiene texto y fotos (URLs públicas de S3, una por línea). Los marcados
 * «send_on_order» se mandan solos al registrar un pedido.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaInfoTopicService {

    private static final String COLUMNS = "id, title, when_to_use, body, image_urls, send_on_order, active, sort_order";
    static final int MAX_IMAGES = 6;

    private final JdbcTemplate jdbc;
    private final WaAccessGuard guard;

    private volatile boolean tableReady;

    public boolean ready() {
        if (tableReady) {
            return true;
        }
        try {
            tableReady = Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_name = 'wa_info_topic')", Boolean.class));
            return tableReady;
        } catch (Exception ex) {
            return false;
        }
    }

    // ------------------------------------------------------------------ pantalla

    public List<Map<String, Object>> list() throws BusinessException {
        guard.assertCanView();
        return ready() ? load(false) : List.of();
    }

    public Map<String, Object> save(Map<String, Object> in) throws BusinessException {
        guard.assertCanEdit();
        if (!ready()) {
            throw new BusinessException("Falta correr el script de WhatsApp (tabla wa_info_topic).");
        }
        String title = clean(in.get("title"), 120);
        if (title == null) {
            throw new BusinessException("El tema necesita un título.");
        }
        String whenToUse = clean(in.get("when_to_use"), 500);
        String body = clean(in.get("body"), 4000);
        List<String> images = new ArrayList<>();
        if (in.get("images") instanceof List<?> list) {
            for (Object o : list) {
                String url = o == null ? "" : o.toString().trim();
                if (url.startsWith("https://") && images.size() < MAX_IMAGES) {
                    images.add(url);
                }
            }
        }
        if (body == null && images.isEmpty()) {
            throw new BusinessException("Agrega un texto o al menos una foto.");
        }
        String imageUrls = images.isEmpty() ? null : String.join("\n", images);
        boolean sendOnOrder = Boolean.TRUE.equals(in.get("send_on_order"));
        boolean active = !Boolean.FALSE.equals(in.get("active"));
        int sort = in.get("sort_order") instanceof Number n ? n.intValue() : 0;

        Long id = in.get("id") instanceof Number n ? n.longValue() : null;
        if (id == null) {
            KeyHolder keys = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("INSERT INTO wa_info_topic (title, when_to_use, body, image_urls, "
                        + "send_on_order, active, sort_order, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, NOW())", new String[]{"id"});
                ps.setString(1, title);
                ps.setString(2, whenToUse);
                ps.setString(3, body);
                ps.setString(4, imageUrls);
                ps.setBoolean(5, sendOnOrder);
                ps.setBoolean(6, active);
                ps.setInt(7, sort);
                return ps;
            }, keys);
            id = keys.getKey() == null ? null : keys.getKey().longValue();
        } else {
            int n = jdbc.update("UPDATE wa_info_topic SET title = ?, when_to_use = ?, body = ?, image_urls = ?, send_on_order = ?, "
                    + "active = ?, sort_order = ?, updated_at = NOW() WHERE id = ?", title, whenToUse, body, imageUrls, sendOnOrder,
                    active, sort, id);
            if (n == 0) {
                throw new BusinessException("Ese tema ya no existe.");
            }
        }
        return jdbc.queryForList("SELECT " + COLUMNS + " FROM wa_info_topic WHERE id = ?", id).stream()
                .map(WaInfoTopicService::withImages).findFirst().orElseThrow();
    }

    public void delete(long id) throws BusinessException {
        guard.assertCanEdit();
        if (ready()) {
            jdbc.update("DELETE FROM wa_info_topic WHERE id = ?", id);
        }
    }

    // ------------------------------------------------------------------ bot

    /** Temas activos para el bot; sin tabla o con error, ninguno (el bot sigue funcionando). */
    List<Map<String, Object>> activeTopics() {
        try {
            return ready() ? load(true) : List.of();
        } catch (Exception ex) {
            log.warn("WhatsApp: no se pudieron leer los temas de la tienda: {}", ex.getMessage());
            return List.of();
        }
    }

    private List<Map<String, Object>> load(boolean onlyActive) {
        return jdbc.queryForList("SELECT " + COLUMNS + " FROM wa_info_topic" + (onlyActive ? " WHERE active" : "")
                + " ORDER BY sort_order, id").stream().map(WaInfoTopicService::withImages).toList();
    }

    private static Map<String, Object> withImages(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>(row);
        out.put("images", images(row.get("image_urls")));
        out.remove("image_urls");
        return out;
    }

    @SuppressWarnings("unchecked")
    static List<String> images(Object raw) {
        if (raw instanceof List<?> list) {
            return (List<String>) list;
        }
        if (raw == null) {
            return List.of();
        }
        return Arrays.stream(raw.toString().split("\\s*\\n\\s*")).map(String::trim).filter(u -> u.startsWith("http")).toList();
    }

    private static String clean(Object value, int max) {
        if (value == null) {
            return null;
        }
        String s = value.toString().trim();
        if (s.isEmpty()) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) : s;
    }
}
