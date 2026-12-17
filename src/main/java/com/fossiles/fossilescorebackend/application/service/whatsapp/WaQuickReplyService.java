package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Respuestas rápidas del asesor: en el chat se escribe «/nombre» y sale el mensaje guardado. Son del equipo: las crea y
 * las usa cualquiera que contesta en Conversaciones. {nombre} y {codigo} los llena la pantalla con los datos del cliente.
 */
@Service
@RequiredArgsConstructor
public class WaQuickReplyService {

    static final int MAX_SHORTCUT = 30;
    /** Límite de un texto de WhatsApp. */
    static final int MAX_BODY = 4096;

    private final JdbcTemplate jdbc;
    private final WaAccessGuard guard;

    private boolean ready() {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT TO_REGCLASS('wa_quick_reply') IS NOT NULL", Boolean.class));
    }

    public List<Map<String, Object>> list() throws BusinessException {
        guard.assertCanView();
        return ready()
                ? jdbc.queryForList("SELECT id, shortcut, body, updated_at FROM wa_quick_reply ORDER BY shortcut")
                : List.of();
    }

    public List<Map<String, Object>> save(Map<String, Object> in) throws BusinessException {
        guard.assertCanView();
        if (!ready()) {
            throw new BusinessException("Falta correr el script 10 de WhatsApp (respuestas rápidas y venta desde el chat).");
        }
        String shortcut = shortcut(in.get("shortcut"));
        if (shortcut.isEmpty()) {
            throw new BusinessException("Ponle un nombre corto, por ejemplo /envio.");
        }
        String body = in.get("body") == null ? "" : in.get("body").toString().strip();
        if (body.isEmpty()) {
            throw new BusinessException("Escribe el mensaje que se va a mandar.");
        }
        if (body.length() > MAX_BODY) {
            throw new BusinessException("El mensaje es muy largo: WhatsApp acepta hasta " + MAX_BODY + " caracteres.");
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        Long userId = guard.currentUserId();
        try {
            if (in.get("id") instanceof Number id) {
                int n = jdbc.update("UPDATE wa_quick_reply SET shortcut = ?, body = ?, updated_by = ?, updated_at = ? WHERE id = ?",
                        shortcut, body, userId, now, id.longValue());
                if (n == 0) {
                    throw new BusinessException("Esa respuesta ya no existe. Actualiza la lista.");
                }
            } else {
                jdbc.update("INSERT INTO wa_quick_reply (shortcut, body, created_by, updated_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)", shortcut, body, userId, userId, now, now);
            }
        } catch (DuplicateKeyException ex) {
            throw new BusinessException("Ya hay una respuesta con el nombre /" + shortcut + ".");
        }
        return list();
    }

    public List<Map<String, Object>> delete(long id) throws BusinessException {
        guard.assertCanView();
        if (ready()) {
            jdbc.update("DELETE FROM wa_quick_reply WHERE id = ?", id);
        }
        return list();
    }

    /** «/Envío a casa» → «envio-a-casa»: sin diagonal, tildes ni espacios, para escribirlo rápido. */
    static String shortcut(Object raw) {
        String s = Normalizer.normalize(raw == null ? "" : raw.toString(), Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).trim().replaceAll("^/+", "").trim()
                .replaceAll("\\s+", "-").replaceAll("[^a-z0-9_-]", "");
        return s.length() <= MAX_SHORTCUT ? s : s.substring(0, MAX_SHORTCUT);
    }
}
