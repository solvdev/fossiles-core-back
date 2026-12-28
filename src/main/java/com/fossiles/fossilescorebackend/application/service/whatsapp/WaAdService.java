package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * Anuncios y publicaciones de Meta con botón de mensaje. Cuando el cliente toca «Enviar mensaje», Meta manda junto a su
 * primer mensaje de dónde viene (título, texto, enlace y miniatura). Aquí se guarda para que el asesor lo vea en la
 * conversación, para que el bot conteste sobre ese producto y para contar cuántos chats trae cada anuncio.
 * <p>Tablas wa_ad / wa_ad_hit (script 13). Sin ellas el anuncio igual se muestra y el bot lo ve; solo no se puede
 * amarrar a un producto ni contar.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaAdService {

    /** Días que el bot recuerda de qué anuncio llegó el cliente. */
    private static final int CONTEXT_DAYS = 3;
    private static final int MAX_TEXT = 400;

    private final JdbcTemplate jdbc;
    private final WaMediaService media;
    private final WaAccessGuard guard;
    private final WaSettingsService settings;
    private final ObjectMapper objectMapper;

    private volatile Boolean ready;

    /** Lo que Meta dice del anuncio. sourceId puede venir vacío en publicaciones viejas: entonces se usa el enlace. */
    public record Referral(String sourceId, String sourceType, String sourceUrl, String headline, String body, String imageUrl) {
        String key() {
            String k = sourceId != null && !sourceId.isBlank() ? sourceId : sourceUrl;
            return k == null || k.isBlank() ? null : (k.length() > 200 ? k.substring(0, 200) : k.trim());
        }
    }

    /** Bloque «referral» de un mensaje de WhatsApp (anuncio de clic a WhatsApp o publicación con botón), o null. */
    public static Referral fromWhatsApp(JsonNode referral) {
        if (referral == null || !referral.isObject()) {
            return null;
        }
        String image = referral.path("image_url").asText("");
        if (image.isBlank()) {
            image = referral.path("thumbnail_url").asText("");
        }
        Referral r = new Referral(referral.path("source_id").asText(""), referral.path("source_type").asText(""),
                referral.path("source_url").asText(""), referral.path("headline").asText(""), referral.path("body").asText(""),
                image);
        return r.key() == null && r.headline().isBlank() ? null : r;
    }

    /** Bloque «referral» de Messenger / Instagram cuando el cliente llega desde un anuncio, o null. */
    public static Referral fromSocial(JsonNode referral) {
        if (referral == null || !referral.isObject()) {
            return null;
        }
        JsonNode ad = referral.path("ads_context_data");
        String adId = referral.path("ad_id").asText("");
        if (adId.isBlank() && ad.isMissingNode()) {
            return null; // enlace m.me o código QR: no es un anuncio
        }
        String image = ad.path("photo_url").asText("");
        return new Referral(adId.isBlank() ? ad.path("post_id").asText("") : adId, "ad", "", ad.path("ad_title").asText(""),
                "", image);
    }

    private boolean tablesReady() {
        Boolean r = ready;
        if (r == null || !r) {
            try {
                r = Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_name = 'wa_ad_hit')", Boolean.class));
            } catch (Exception ex) {
                r = false;
            }
            ready = r;
        }
        return r;
    }

    /**
     * Registra que un cliente llegó desde ese anuncio. Devuelve la tarjeta (JSON) que se guarda con el mensaje para
     * mostrarla en la conversación: sourceId, sourceType, url, headline, body, image (miniatura ya en S3, o null).
     */
    public String register(long contactId, String platform, Referral r) {
        String key = r.key();
        String image = null;
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        if (key != null && tablesReady()) {
            try {
                List<Map<String, Object>> known = jdbc.queryForList("SELECT id, image_url FROM wa_ad WHERE source_id = ?", key);
                long adId;
                if (known.isEmpty()) {
                    image = media.saveFromUrl(r.imageUrl());
                    adId = jdbc.queryForObject("INSERT INTO wa_ad (source_id, source_type, platform, headline, body, source_url, "
                                    + "image_url, first_seen_at, last_seen_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
                                    + "ON CONFLICT (source_id) DO UPDATE SET last_seen_at = EXCLUDED.last_seen_at RETURNING id",
                            Long.class, key, cut(r.sourceType(), 20), platform, blankToNull(r.headline()), blankToNull(r.body()),
                            blankToNull(r.sourceUrl()), image, now, now);
                } else {
                    adId = ((Number) known.get(0).get("id")).longValue();
                    image = (String) known.get(0).get("image_url");
                    if (image == null) {
                        image = media.saveFromUrl(r.imageUrl());
                    }
                    // El título y el texto se refrescan: Marketing puede haber editado el anuncio.
                    jdbc.update("UPDATE wa_ad SET last_seen_at = ?, image_url = COALESCE(image_url, ?), "
                                    + "headline = COALESCE(?, headline), body = COALESCE(?, body), source_url = COALESCE(?, source_url) "
                                    + "WHERE id = ?", now, image, blankToNull(r.headline()), blankToNull(r.body()),
                            blankToNull(r.sourceUrl()), adId);
                }
                jdbc.update("INSERT INTO wa_ad_hit (ad_id, contact_id, created_at) VALUES (?, ?, ?)", adId, contactId, now);
            } catch (Exception ex) {
                log.warn("Anuncios: no se pudo registrar el anuncio {}: {}", key, ex.getMessage());
            }
        } else {
            image = media.saveFromUrl(r.imageUrl());
        }
        ObjectNode card = objectMapper.createObjectNode();
        card.put("sourceId", key);
        card.put("sourceType", r.sourceType());
        card.put("url", r.sourceUrl());
        card.put("headline", r.headline());
        card.put("body", r.body());
        card.put("image", image);
        return card.toString();
    }

    /** Texto que queda en la conversación (y que lee la IA) cuando el cliente llega desde un anuncio. */
    public static String describe(Referral r) {
        StringBuilder sb = new StringBuilder("[Llegó desde ")
                .append("post".equalsIgnoreCase(r.sourceType()) ? "una publicación" : "un anuncio").append(" de Facebook / Instagram]");
        if (r.headline() != null && !r.headline().isBlank()) {
            sb.append(" «").append(clip(r.headline())).append('»');
        }
        if (r.body() != null && !r.body().isBlank()) {
            sb.append(" — ").append(clip(r.body()));
        }
        return sb.toString();
    }

    /** Enlace de la miniatura guardada en la tarjeta de un mensaje ANUNCIO, o null. */
    public String imageOf(Object cardJson) {
        try {
            String url = objectMapper.readTree(String.valueOf(cardJson)).path("image").asText("");
            return url.startsWith("https://") ? url : null;
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * Para el prompt del bot: de qué anuncio llegó este cliente en los últimos días y, si Marketing lo amarró, qué
     * producto o categoría es. null si no llegó de ninguno.
     */
    public String contextFor(long contactId, boolean seesPhotos) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT body, template_params FROM wa_message "
                            + "WHERE contact_id = ? AND direction = 'IN' AND msg_type = ? AND created_at >= ? "
                            + "ORDER BY created_at DESC, id DESC LIMIT 1", contactId, WaStore.T_AD,
                    Timestamp.valueOf(LocalDateTime.now().minusDays(CONTEXT_DAYS)));
            if (rows.isEmpty()) {
                return null;
            }
            JsonNode card = objectMapper.readTree(String.valueOf(rows.get(0).get("template_params")));
            String headline = card.path("headline").asText("").trim();
            String body = card.path("body").asText("").trim();
            StringBuilder sb = new StringBuilder("Tocó «Enviar mensaje» en una publicación de Fossiles");
            if (!headline.isEmpty()) {
                sb.append(" titulada «").append(clip(headline)).append('»');
            }
            if (!body.isEmpty()) {
                sb.append(" (texto: ").append(clip(body)).append(')');
            }
            sb.append(". Aunque solo salude o pida «más información» o «precio», se refiere a lo de esa publicación: no le "
                    + "preguntes qué busca, contéstale de una vez sobre eso. Los precios y promociones salen de tus "
                    + "herramientas, no del texto de la publicación.");
            Map<String, Object> link = linkOf(card.path("sourceId").asText(""));
            if (link != null && link.get("product_code") != null) {
                sb.append("\nMarketing indicó que la publicación es del producto «").append(link.get("product_name"))
                        .append("» (código ").append(link.get("product_code")).append(", solo para tus herramientas): usa ")
                        .append("ver_producto y manda su foto con enviar_fotos en esta misma respuesta.");
            } else if (link != null && link.get("category_name") != null) {
                sb.append("\nMarketing indicó que la publicación es de la categoría «").append(link.get("category_name"))
                        .append("»: muéstrale esa categoría con mostrar_catalogo en esta misma respuesta.");
            } else {
                sb.append("\nNo está amarrada a un producto: búscalo por el título con buscar_productos");
                if (seesPhotos && card.path("image").asText("").startsWith("https://")) {
                    sb.append("; la imagen de la publicación va adjunta: si el título no alcanza, usa identificar_producto_de_foto");
                }
                sb.append(". Si no lo encuentras, pregúntale cuál producto de la publicación le interesó.");
            }
            if (link != null && link.get("note") != null && !String.valueOf(link.get("note")).isBlank()) {
                sb.append("\nIndicación de Marketing para esta publicación: ").append(String.valueOf(link.get("note")).replace("\n", " "));
            }
            return sb.toString();
        } catch (Exception ex) {
            log.debug("Anuncios: no se pudo armar el contexto del contacto {}: {}", contactId, ex.getMessage());
            return null;
        }
    }

    private Map<String, Object> linkOf(String sourceId) {
        if (sourceId == null || sourceId.isBlank() || !tablesReady()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT a.note, p.code AS product_code, p.name AS product_name, "
                + "c.name AS category_name FROM wa_ad a LEFT JOIN product p ON p.id = a.product_id "
                + "LEFT JOIN product_category c ON c.id = a.category_id WHERE a.source_id = ?", sourceId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ------------------------------------------------------------------ pantalla (Configuración > Anuncios de Meta)

    /** Anuncios que han traído clientes, del más reciente al más viejo, con chats y ventas en línea que trajo cada uno. */
    public Map<String, Object> list() throws BusinessException {
        guard.assertCanView();
        if (!tablesReady()) {
            return Map.of("ready", false, "ads", List.of());
        }
        int days = Math.max(1, Math.min(90, settings.getInt(WaSettingsService.RESULTS_ATTRIBUTION_DAYS, 14)));
        List<Map<String, Object>> ads = jdbc.queryForList("""
                SELECT a.id, a.source_id, a.source_type, a.platform, a.headline, a.body, a.source_url, a.image_url,
                       a.product_id, a.category_id, a.note, a.first_seen_at, a.last_seen_at,
                       p.code AS product_code, p.name AS product_name, c.name AS category_name,
                       (SELECT COUNT(DISTINCT h.contact_id) FROM wa_ad_hit h WHERE h.ad_id = a.id) AS contacts,
                       (SELECT COUNT(DISTINCT o.id)
                          FROM wa_ad_hit h
                          JOIN wa_contact ct ON ct.id = h.contact_id
                          JOIN online_sale o
                            ON RIGHT(REGEXP_REPLACE(o.phone, '\\D', '', 'g'), 8)
                               = RIGHT(CASE WHEN ct.phone LIKE 'fb:%' OR ct.phone LIKE 'ig:%' THEN ct.customer_phone ELSE ct.phone END, 8)
                           AND COALESCE(o.created_at, CAST(o.sale_date AS TIMESTAMP)) >= h.created_at
                           AND COALESCE(o.created_at, CAST(o.sale_date AS TIMESTAMP)) < h.created_at + (? * INTERVAL '1 day')
                           AND COALESCE(o.status, '') NOT IN ('ANULADA', 'CANCELADO')
                         WHERE h.ad_id = a.id) AS online_sales
                  FROM wa_ad a
                  LEFT JOIN product p ON p.id = a.product_id
                  LEFT JOIN product_category c ON c.id = a.category_id
                 ORDER BY a.last_seen_at DESC
                 LIMIT 200""", days);
        return Map.of("ready", true, "attributionDays", days, "ads", ads);
    }

    /** Amarra el anuncio a un producto o a una categoría (o lo deja libre) y guarda la indicación para el bot. */
    public Map<String, Object> update(long id, Map<String, Object> body) throws BusinessException {
        guard.assertCanEdit();
        if (!tablesReady()) {
            throw new BusinessException("Falta correr el script 13 (anuncios de Meta) en la base de datos.");
        }
        Long productId = longOf(body.get("productId"));
        Long categoryId = longOf(body.get("categoryId"));
        if (productId != null) {
            List<Long> category = jdbc.queryForList("SELECT category_id FROM product WHERE id = ?", Long.class, productId);
            if (category.isEmpty()) {
                throw new BusinessException("Ese producto ya no existe.");
            }
            categoryId = category.get(0);
        }
        String note = body.get("note") == null ? null : blankToNull(cut(String.valueOf(body.get("note")).trim(), 600));
        int rows = jdbc.update("UPDATE wa_ad SET product_id = ?, category_id = ?, note = ? WHERE id = ?", productId, categoryId,
                note, id);
        if (rows == 0) {
            throw new BusinessException("Ese anuncio ya no existe.");
        }
        return list();
    }

    private static Long longOf(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        try {
            return value == null || String.valueOf(value).isBlank() ? null : Long.valueOf(String.valueOf(value).trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static String clip(String text) {
        String t = text.replaceAll("\\s+", " ").trim();
        return t.length() > MAX_TEXT ? t.substring(0, MAX_TEXT) + "…" : t;
    }

    private static String cut(String text, int max) {
        return text == null ? null : text.length() > max ? text.substring(0, max) : text;
    }

    private static String blankToNull(String text) {
        return text == null || text.isBlank() ? null : text;
    }
}
