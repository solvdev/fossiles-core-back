package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Etiquetas del chat. Cuatro son fijas (el sistema las usa: venta en línea, kiosco, seguimiento, requiere asesor) y el
 * equipo crea las demás desde la conversación. Son compartidas: las ve y las pone cualquiera que contesta. En el
 * contacto se guardan como siempre, en {@code wa_contact.tags}; la tabla {@code wa_chat_label} (script 11) solo dice
 * cuáles existen, con su nombre y color.
 */
@Service
@RequiredArgsConstructor
public class WaChatLabelService {

    static final int MAX_NAME = 24;
    private static final Set<String> COLORS = Set.of("gray", "green", "blue", "yellow", "red", "purple", "orange");
    /** Etiquetas que pone el sistema: no se pueden crear ni borrar a mano. */
    private static final Set<String> RESERVED = Set.of(WaStore.CH_VENTA_LINEA, WaStore.CH_KIOSCO, "SEGUIMIENTO",
            "REQUIERE_ASESOR", "NO_WHATSAPP", "LIMITE_BOT", "PEDIDO_LISTO", "PRUEBA", "FACEBOOK", "INSTAGRAM", "ANUNCIO",
            WaStore.TAG_BOT_CHAT, "VENTA_BOT", "REGLA_ASESORA", WaStore.TAG_HOMBRE, WaStore.TAG_MUJER);

    private final JdbcTemplate jdbc;
    private final WaAccessGuard guard;

    private volatile boolean tableReady;

    private boolean ready() {
        if (!tableReady) {
            tableReady = Boolean.TRUE.equals(jdbc.queryForObject("SELECT TO_REGCLASS('wa_chat_label') IS NOT NULL", Boolean.class));
        }
        return tableReady;
    }

    private static Map<String, Object> fixed(String tag, String name, String color) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", null);
        row.put("tag", tag);
        row.put("name", name);
        row.put("color", color);
        row.put("fixed", true);
        return row;
    }

    /** Las fijas primero y luego las del equipo por nombre. */
    public List<Map<String, Object>> list() throws BusinessException {
        guard.assertCanView();
        List<Map<String, Object>> out = new ArrayList<>();
        out.add(fixed(WaStore.CH_VENTA_LINEA, "Venta en línea", "green"));
        out.add(fixed(WaStore.CH_KIOSCO, "Kiosco", "blue"));
        out.add(fixed("SEGUIMIENTO", "Seguimiento", "yellow"));
        out.add(fixed("REQUIERE_ASESOR", "Requiere asesor", "red"));
        if (ready()) {
            out.addAll(jdbc.queryForList("SELECT id, tag, name, color, FALSE AS fixed FROM wa_chat_label ORDER BY LOWER(name)"));
        }
        return out;
    }

    /** ¿Esa etiqueta la creó el equipo? (las fijas las valida quien llama). */
    public boolean exists(String tag) {
        if (tag == null || tag.isEmpty() || !ready()) {
            return false;
        }
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM wa_chat_label WHERE tag = ?", Integer.class, tag);
        return n != null && n > 0;
    }

    /** Crea una etiqueta ({ name, color }) o le cambia nombre y color ({ id, name, color }); la clave no cambia. */
    public List<Map<String, Object>> save(Map<String, Object> in) throws BusinessException {
        guard.assertCanView();
        if (!ready()) {
            throw new BusinessException("Falta correr el script 11 de WhatsApp (notificaciones y etiquetas del chat).");
        }
        String name = in.get("name") == null ? "" : in.get("name").toString().replace(",", " ").strip().replaceAll("\\s+", " ");
        if (name.isEmpty()) {
            throw new BusinessException("Escribe el nombre de la etiqueta.");
        }
        if (name.length() > MAX_NAME) {
            throw new BusinessException("El nombre es muy largo: máximo " + MAX_NAME + " letras.");
        }
        String color = in.get("color") == null ? "gray" : in.get("color").toString().trim().toLowerCase();
        if (!COLORS.contains(color)) {
            color = "gray";
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        if (in.get("id") instanceof Number id) {
            int n = jdbc.update("UPDATE wa_chat_label SET name = ?, color = ?, updated_at = ? WHERE id = ?", name, color, now,
                    id.longValue());
            if (n == 0) {
                throw new BusinessException("Esa etiqueta ya no existe. Actualiza la lista.");
            }
            return list();
        }
        String tag = WaStore.normalizeTag(name);
        if (RESERVED.contains(tag)) {
            throw new BusinessException("Ese nombre lo usa el sistema. Elige otro.");
        }
        try {
            jdbc.update("INSERT INTO wa_chat_label (tag, name, color, created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?)",
                    tag, name, color, guard.currentUserId(), now, now);
        } catch (DuplicateKeyException ex) {
            throw new BusinessException("Ya hay una etiqueta con ese nombre.");
        }
        return list();
    }

    /** Borra la etiqueta y la quita de todos los chats que la tenían. */
    @Transactional(rollbackFor = Exception.class)
    public List<Map<String, Object>> delete(long id) throws BusinessException {
        guard.assertCanView();
        if (ready()) {
            List<String> tags = jdbc.queryForList("SELECT tag FROM wa_chat_label WHERE id = ?", String.class, id);
            if (!tags.isEmpty()) {
                String tag = tags.get(0);
                // tags se guarda como «,A,B,»: se quita «,TAG» y, si queda solo la coma, se deja vacío.
                jdbc.update("UPDATE wa_contact SET tags = NULLIF(REPLACE(tags, ?, ','), ','), updated_at = ? WHERE tags LIKE ?",
                        "," + tag + ",", Timestamp.valueOf(LocalDateTime.now()), "%," + tag + ",%");
                jdbc.update("DELETE FROM wa_chat_label WHERE id = ?", id);
            }
        }
        return list();
    }
}
