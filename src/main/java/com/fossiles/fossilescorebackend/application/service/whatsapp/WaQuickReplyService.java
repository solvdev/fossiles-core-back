package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Respuestas rápidas del asesor: en el chat se escribe «/nombre» y sale el mensaje guardado. Son del equipo: las crea y
 * las usa cualquiera que contesta en Conversaciones. {nombre} y {codigo} los llena la pantalla con los datos del cliente.
 * Cada respuesta puede llevar fotos (columna photos, un enlace por línea): al elegirla quedan adjuntas en el chat.
 */
@Service
@RequiredArgsConstructor
public class WaQuickReplyService {

    static final int MAX_SHORTCUT = 30;
    /** Límite de un texto de WhatsApp. */
    static final int MAX_BODY = 4096;
    static final int MAX_PHOTOS = 5;

    private final JdbcTemplate jdbc;
    private final WaAccessGuard guard;
    private final WaMediaService media;

    private volatile boolean tableReady;
    private volatile boolean photosColumnReady;

    private boolean ready() {
        if (!tableReady) {
            tableReady = Boolean.TRUE.equals(jdbc.queryForObject("SELECT TO_REGCLASS('wa_quick_reply') IS NOT NULL", Boolean.class));
        }
        return tableReady;
    }

    /** La columna de fotos llega con el script 12; sin ella las respuestas siguen siendo solo texto. */
    private boolean photosReady() {
        if (!photosColumnReady) {
            photosColumnReady = Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM information_schema.columns "
                    + "WHERE table_name = 'wa_quick_reply' AND column_name = 'photos')", Boolean.class));
        }
        return photosColumnReady;
    }

    public List<Map<String, Object>> list() throws BusinessException {
        guard.assertCanView();
        if (!ready()) {
            return List.of();
        }
        boolean photos = photosReady();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT id, shortcut, body, updated_at"
                + (photos ? ", photos" : "") + " FROM wa_quick_reply ORDER BY shortcut")) {
            Map<String, Object> item = new LinkedHashMap<>(row);
            item.put("photos", links(row.get("photos")));
            out.add(item);
        }
        return out;
    }

    /** Sube una foto para una respuesta rápida (JPG o PNG, hasta 5 MB) y devuelve su enlace. */
    public Map<String, Object> uploadPhoto(org.springframework.web.multipart.MultipartFile file) throws BusinessException {
        guard.assertCanView();
        if (!ready() || !photosReady()) {
            throw new BusinessException("Falta correr el script 12 de WhatsApp (fotos en respuestas rápidas).");
        }
        return Map.of("url", media.saveUpload(file));
    }

    /** El enlace es de una foto guardada en alguna respuesta rápida: solo esas se pueden mandar por enlace. */
    public void assertPhoto(String url) throws BusinessException {
        guard.assertCanView();
        String link = url == null ? "" : url.strip();
        boolean found = !link.isEmpty() && ready() && photosReady()
                && jdbc.queryForList("SELECT photos FROM wa_quick_reply WHERE photos LIKE ?", String.class,
                        "%" + link.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%")
                .stream().anyMatch(p -> links(p).contains(link));
        if (!found) {
            throw new BusinessException("Esa foto ya no está en las respuestas rápidas. Quítala y adjúntala de nuevo.");
        }
    }

    private static List<String> links(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw != null) {
            for (String line : raw.toString().split("\\R")) {
                if (!line.isBlank()) {
                    out.add(line.strip());
                }
            }
        }
        return out;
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
        List<String> photos = new ArrayList<>();
        if (in.get("photos") instanceof List<?> raw) {
            for (Object o : raw) {
                String link = o == null ? "" : o.toString().strip();
                if (link.isEmpty() || photos.contains(link)) {
                    continue;
                }
                if (!link.startsWith("https://") || link.chars().anyMatch(Character::isWhitespace)) {
                    throw new BusinessException("Una de las fotos no se subió bien. Quítala y agrégala de nuevo.");
                }
                photos.add(link);
            }
        }
        if (photos.size() > MAX_PHOTOS) {
            throw new BusinessException("Cada respuesta lleva hasta " + MAX_PHOTOS + " fotos.");
        }
        boolean withPhotos = photosReady();
        if (!photos.isEmpty() && !withPhotos) {
            throw new BusinessException("Falta correr el script 12 de WhatsApp (fotos en respuestas rápidas).");
        }
        if (body.isEmpty() && photos.isEmpty()) {
            throw new BusinessException("Escribe el mensaje o agrega una foto.");
        }
        if (body.length() > MAX_BODY) {
            throw new BusinessException("El mensaje es muy largo: WhatsApp acepta hasta " + MAX_BODY + " caracteres.");
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        Long userId = guard.currentUserId();
        Long saved;
        try {
            if (in.get("id") instanceof Number id) {
                int n = jdbc.update("UPDATE wa_quick_reply SET shortcut = ?, body = ?, updated_by = ?, updated_at = ? WHERE id = ?",
                        shortcut, body, userId, now, id.longValue());
                if (n == 0) {
                    throw new BusinessException("Esa respuesta ya no existe. Actualiza la lista.");
                }
                saved = id.longValue();
            } else {
                saved = jdbc.queryForObject("INSERT INTO wa_quick_reply (shortcut, body, created_by, updated_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?) RETURNING id", Long.class, shortcut, body, userId, userId, now, now);
            }
            if (withPhotos && saved != null) {
                jdbc.update("UPDATE wa_quick_reply SET photos = ? WHERE id = ?",
                        photos.isEmpty() ? null : String.join("\n", photos), saved);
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
