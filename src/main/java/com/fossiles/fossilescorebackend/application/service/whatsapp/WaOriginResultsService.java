package com.fossiles.fossilescorebackend.application.service.whatsapp;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

/**
 * Resultados por origen: cada venta del período cuenta una sola vez y cae en un solo origen.
 * <p>Orden de prioridad: página web (el pedido entró por la tienda) → anuncio de Meta (el chat llegó de un anuncio) →
 * remarketing (canjeó un código, o recibió oferta/campaña/cumpleaños en los N días anteriores) → chat de venta en línea
 * (la venta se creó desde el chat, o el cliente escribió antes de comprar en línea) → recompra tras factura (solo
 * recibió su factura un día anterior) → sin relación con WhatsApp.</p>
 * <p>«Confirmado» = hay un dato que lo prueba (código canjeado, venta creada desde el chat, pedido de la web, chat que
 * llegó de un anuncio). Lo demás es «probable»: solo coincide el celular y el plazo.</p>
 * <p>En venta en línea cada fila es una venta (el número de venta se repite entre fechas, por eso se usa el id).</p>
 * <p>Una venta entra al periodo por su fecha de venta ({@code sale_date}), para que cuadre con Ventas en línea y el
 * POS; si se registró otro día (pedido de la página confirmado después), su hora se toma como el mediodía de esa fecha.</p>
 * <p>Las tablas de WhatsApp guardan la hora del servidor y las ventas la de Guatemala: {@code :tz} las iguala.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaOriginResultsService {

    private final JdbcTemplate jdbc;

    private static final String P8 = "RIGHT(CASE WHEN c.phone LIKE 'fb:%' OR c.phone LIKE 'ig:%' THEN c.customer_phone ELSE c.phone END, 8)";
    private static final String NOT_TEST = "(:includeTest OR COALESCE(c.tags, '') NOT LIKE '%,PRUEBA,%')";
    private static final String OFFERS = "('REMARKETING', 'CAMPANA', 'CUMPLE')";
    private static final String LOCAL = "COALESCE(m.sent_at, m.created_at) + MAKE_INTERVAL(hours => :tz)";
    /** Hora del servidor «ahora», para comparar con las tablas de WhatsApp. */
    private static final String NOW_SERVER = "(CAST(:now AS TIMESTAMP) - MAKE_INTERVAL(hours => :tz))";

    private static final String ADS = """
              UNION ALL
              SELECT %s, 'AD', h.created_at + MAKE_INTERVAL(hours => :tz)
                FROM wa_ad_hit h JOIN wa_contact c ON c.id = h.contact_id
               WHERE h.created_at + MAKE_INTERVAL(hours => :tz) >= CAST(:from AS TIMESTAMP) - MAKE_INTERVAL(days => :days)
                 AND h.created_at + MAKE_INTERVAL(hours => :tz) < :to
            """.formatted(P8);

    /** Todas las ventas válidas (para saber si alguien ya había comprado o compró después). */
    private static final String ALL_SALES = """
            SELECT RIGHT(REGEXP_REPLACE(phone, '\\D', '', 'g'), 8) AS p8, COALESCE(sold_at, created_at, CAST(sale_date AS TIMESTAMP)) AS at
              FROM kiosk_sale WHERE phone IS NOT NULL AND COALESCE(status, '') <> 'VOID' AND NOT COALESCE(test_sale, FALSE)
            UNION ALL
            SELECT RIGHT(REGEXP_REPLACE(phone, '\\D', '', 'g'), 8), COALESCE(created_at, CAST(sale_date AS TIMESTAMP))
              FROM online_sale WHERE phone IS NOT NULL AND COALESCE(status, '') NOT IN ('ANULADA', 'CANCELADO')
            """;

    private static final String CLASSIFIED = """
            WITH sales AS (
              SELECT 'KIOSCO' AS channel, CAST(s.id AS VARCHAR) AS sale_key, s.id AS sale_id,
                     COALESCE(s.sale_number, CAST(s.id AS VARCHAR)) AS sale_ref,
                     CASE WHEN CAST(COALESCE(s.sold_at, s.created_at) AS DATE) = s.sale_date THEN COALESCE(s.sold_at, s.created_at)
                          ELSE CAST(s.sale_date AS TIMESTAMP) + INTERVAL '12 hours' END AS at, COALESCE(s.total_amount, 0) AS amount,
                     RIGHT(REGEXP_REPLACE(COALESCE(s.phone, ''), '\\D', '', 'g'), 8) AS p8, CAST(NULL AS VARCHAR) AS network,
                     s.customer_name
                FROM kiosk_sale s
               WHERE COALESCE(s.status, '') <> 'VOID' AND (:includeTest OR NOT COALESCE(s.test_sale, FALSE))
                 AND s.sale_date >= CAST(:from AS DATE) AND s.sale_date < CAST(:to AS DATE)
              UNION ALL
              SELECT 'EN_LINEA', CAST(o.id AS VARCHAR), o.id, COALESCE(o.sale_number, CAST(o.id AS VARCHAR)),
                     CASE WHEN CAST(o.created_at AS DATE) = o.sale_date THEN o.created_at
                          ELSE CAST(o.sale_date AS TIMESTAMP) + INTERVAL '12 hours' END, COALESCE(o.total_amount, 0),
                     RIGHT(REGEXP_REPLACE(COALESCE(o.phone, ''), '\\D', '', 'g'), 8), o.social_network, o.customer_name
                FROM online_sale o
               WHERE COALESCE(o.status, '') NOT IN ('ANULADA', 'CANCELADO')
                 AND o.sale_date >= CAST(:from AS DATE) AND o.sale_date < CAST(:to AS DATE)
            ), period AS (
              -- El periodo va por la fecha de la venta, igual que Ventas en línea y el POS; «at» solo ordena contra los mensajes.
              SELECT * FROM sales
            ), msgs AS (
              SELECT %1$s AS p8,
                     CASE WHEN m.direction = 'IN' THEN 'IN' WHEN m.purpose = 'FACTURA' THEN 'FAC' ELSE 'RMK' END AS kind,
                     %2$s AS at
                FROM wa_message m JOIN wa_contact c ON c.id = m.contact_id
               WHERE (m.direction = 'IN'
                      OR (m.direction = 'OUT' AND m.purpose IN ('FACTURA', 'REMARKETING', 'CAMPANA', 'CUMPLE')
                          AND m.status IN ('ENVIADO', 'ENTREGADO', 'LEIDO')))
                 AND COALESCE(m.sent_at, m.created_at) >= CAST(:fromSrv AS TIMESTAMP) - MAKE_INTERVAL(days => :days)
                 AND COALESCE(m.sent_at, m.created_at) < :toSrv
                 AND %3$s
              /*ADS*/
            ), linked AS (
              SELECT s.channel, s.sale_key,
                     BOOL_OR(m.kind = 'RMK') AS rmk, BOOL_OR(m.kind = 'IN') AS wrote, BOOL_OR(m.kind = 'AD') AS ad,
                     BOOL_OR(m.kind = 'FAC' AND CAST(m.at AS DATE) < CAST(s.at AS DATE)) AS fac
                FROM period s JOIN msgs m ON m.p8 = s.p8 AND LENGTH(s.p8) = 8 AND m.at < s.at
                 AND m.at >= s.at - MAKE_INTERVAL(days => :days)
               GROUP BY s.channel, s.sale_key
            ), chat AS (
              SELECT CAST(w.online_sale_id AS VARCHAR) AS sale_key, MAX(COALESCE(w.source, 'BOT')) AS source
                FROM wa_order w WHERE w.status = 'VENTA_CREADA' AND w.online_sale_id IS NOT NULL
               GROUP BY w.online_sale_id
            ), codes AS (
              SELECT DISTINCT CASE WHEN UPPER(r.channel) LIKE 'KIO%%' THEN 'KIOSCO' ELSE 'EN_LINEA' END AS channel, r.sale_id
                FROM wa_code_redemption r WHERE r.reverted_at IS NULL AND r.sale_id IS NOT NULL
            ), firsts AS (
              SELECT p8, MIN(at) AS first_at FROM (%4$s) x GROUP BY p8
            ), classified AS (
              SELECT f.*, CASE WHEN f.channel = 'EN_LINEA' AND f.network = 'WEB' THEN 'WEB'
                               WHEN f.ad THEN 'ANUNCIO'
                               WHEN f.code OR f.rmk THEN 'REMARKETING'
                               WHEN f.chat_source IS NOT NULL OR (f.channel = 'EN_LINEA' AND f.wrote) THEN 'CHAT'
                               WHEN f.fac THEN 'RECOMPRA' ELSE 'NINGUNO' END AS origin
                FROM (
                  SELECT s.*, COALESCE(l.rmk, FALSE) AS rmk, COALESCE(l.wrote, FALSE) AS wrote, COALESCE(l.ad, FALSE) AS ad,
                         COALESCE(l.fac, FALSE) AS fac, ch.source AS chat_source, (cd.sale_id IS NOT NULL) AS code,
                         (LENGTH(s.p8) = 8 AND fi.first_at < s.at - INTERVAL '1 hour') AS is_returning
                    FROM period s
                    LEFT JOIN linked l ON l.channel = s.channel AND l.sale_key = s.sale_key
                    LEFT JOIN chat ch ON s.channel = 'EN_LINEA' AND ch.sale_key = s.sale_key
                    LEFT JOIN codes cd ON cd.channel = s.channel AND cd.sale_id = s.sale_id
                    LEFT JOIN firsts fi ON fi.p8 = s.p8
                ) f
            )
            """.formatted(P8, LOCAL, NOT_TEST, ALL_SALES);

    private static final String CONFIRMED = "(code OR chat_source IS NOT NULL OR origin IN ('WEB', 'ANUNCIO'))";

    private <T> T safe(String block, Supplier<T> query) {
        try {
            return query.get();
        } catch (Exception ex) {
            log.warn("Resultados por origen: no se pudo calcular «{}»: {}", block, ex.getMessage());
            return null;
        }
    }

    private volatile boolean adsTable;

    private boolean hasAds() {
        if (adsTable) {
            return true;
        }
        try {
            adsTable = Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_name = 'wa_ad_hit')", Boolean.class));
            return adsTable;
        } catch (Exception ex) {
            return false;
        }
    }

    /**
     * Cada bloque es una consulta independiente: se reparten en «executor» y se juntan en el orden de siempre. Se llama
     * desde el hilo de la petición (no desde uno de «executor»), que solo espera.
     */
    public Map<String, Object> build(NamedParameterJdbcTemplate named, MapSqlParameterSource p, MapSqlParameterSource prev,
                                     Executor executor) {
        boolean ads = hasAds();
        String base = CLASSIFIED.replace("/*ADS*/", ads ? ADS : "");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("adsReady", ads);
        Map<String, CompletableFuture<Object>> blocks = new LinkedHashMap<>();

        String byOrigin = base + """
                SELECT origin, channel, COALESCE(network, '') AS network, COUNT(*) AS sales, COALESCE(SUM(amount), 0) AS amount,
                       COUNT(*) FILTER (WHERE %s) AS confirmed,
                       COALESCE(SUM(amount) FILTER (WHERE %s), 0) AS confirmed_amount,
                       COUNT(*) FILTER (WHERE code) AS with_code,
                       COUNT(*) FILTER (WHERE chat_source = 'BOT') AS by_bot,
                       COUNT(*) FILTER (WHERE chat_source = 'ASESOR') AS by_advisor,
                       COUNT(*) FILTER (WHERE LENGTH(p8) = 8) AS with_phone,
                       COUNT(*) FILTER (WHERE is_returning) AS returning
                  FROM classified GROUP BY 1, 2, 3 ORDER BY 1, 2, 3
                """.formatted(CONFIRMED, CONFIRMED);
        blocks.put("origins", async(executor, () -> safe("orígenes", () -> named.queryForList(byOrigin, p))));
        blocks.put("previous", async(executor, () -> safe("orígenes del periodo anterior", () -> named.queryForList(base + """
                SELECT origin, COUNT(*) AS sales, COALESCE(SUM(amount), 0) AS amount FROM classified GROUP BY 1
                """, prev))));

        blocks.put("sales", async(executor, () -> safe("ventas ligadas", () -> named.queryForList(base + """
                SELECT origin, channel, sale_ref, at, amount, customer_name, p8, code, chat_source, is_returning,
                       %s AS confirmed
                  FROM classified WHERE origin <> 'NINGUNO' ORDER BY at DESC LIMIT 150
                """.formatted(CONFIRMED), p))));

        blocks.put("weekly", async(executor, () -> safe("por semana", () -> named.queryForList(base + """
                SELECT CAST(DATE_TRUNC('week', at) AS DATE) AS week, origin, COUNT(*) AS sales, COALESCE(SUM(amount), 0) AS amount
                  FROM classified WHERE origin <> 'NINGUNO' GROUP BY 1, 2 ORDER BY 1, 2
                """, p))));

        blocks.put("daily", async(executor, () -> safe("por día", () -> named.queryForList(base + """
                SELECT CAST(at AS DATE) AS day, origin, COUNT(*) AS sales, COALESCE(SUM(amount), 0) AS amount
                  FROM classified WHERE origin <> 'NINGUNO' GROUP BY 1, 2 ORDER BY 1, 2
                """, p))));

        blocks.put("products", async(executor, () -> safe("productos por origen", () -> named.queryForList(base + """
                , lines AS (
                  SELECT 'KIOSCO' AS channel, CAST(i.kiosk_sale_id AS VARCHAR) AS sale_key, i.product_id,
                         COALESCE(i.quantity, 0) AS units, COALESCE(i.line_total, 0) AS amount
                    FROM kiosk_sale_item i
                  UNION ALL
                  SELECT 'EN_LINEA', CAST(o.id AS VARCHAR), o.product_id,
                         COALESCE(o.quantity, 0), COALESCE(o.net_amount, 0)
                    FROM online_sale o WHERE COALESCE(o.status, '') NOT IN ('ANULADA', 'CANCELADO')
                )
                , parts AS (
                  -- El total de la venta (con descuentos y envío) se reparte entre sus líneas, para que las categorías
                  -- sumen lo mismo que las ventas.
                  SELECT c.origin, c.sale_key, c.channel, l.product_id, l.units,
                         CASE WHEN SUM(l.amount) OVER (PARTITION BY c.channel, c.sale_key) > 0
                              THEN c.amount * l.amount / SUM(l.amount) OVER (PARTITION BY c.channel, c.sale_key)
                              ELSE c.amount / COUNT(*) OVER (PARTITION BY c.channel, c.sale_key) END AS amount
                    FROM classified c JOIN lines l ON l.channel = c.channel AND l.sale_key = c.sale_key
                   WHERE c.origin <> 'NINGUNO'
                )
                SELECT x.origin, COALESCE(pc.name, 'Sin categoría') AS category, SUM(x.units) AS units,
                       COALESCE(SUM(x.amount), 0) AS amount, COUNT(DISTINCT x.channel || x.sale_key) AS sales
                  FROM parts x
                  LEFT JOIN product p ON p.id = x.product_id
                  LEFT JOIN product_category pc ON pc.id = p.category_id
                 GROUP BY 1, 2 ORDER BY 1, amount DESC
                """, p))));

        blocks.put("offers", async(executor, () -> safe("ofertas", () -> named.queryForList(base + """
                , offer_msgs AS (
                  SELECT %1$s AS p8, m.contact_id, %2$s AS at, m.status,
                         COALESCE(cp.name, NULLIF(m.template_name, ''), m.purpose) AS offer
                    FROM wa_message m JOIN wa_contact c ON c.id = m.contact_id
                    LEFT JOIN wa_campaign cp ON cp.id = m.campaign_id
                   WHERE m.direction = 'OUT' AND m.purpose IN %3$s AND m.status IN ('ENVIADO', 'ENTREGADO', 'LEIDO')
                     AND COALESCE(m.sent_at, m.created_at) >= CAST(:fromSrv AS TIMESTAMP) - MAKE_INTERVAL(days => :days)
                     AND COALESCE(m.sent_at, m.created_at) < :toSrv
                     AND %4$s
                ), sent AS (
                  SELECT offer, COUNT(*) AS messages, COUNT(DISTINCT contact_id) AS reached,
                         COUNT(DISTINCT contact_id) FILTER (WHERE status = 'LEIDO') AS read
                    FROM offer_msgs WHERE at >= :from GROUP BY 1
                ), sold AS (
                  SELECT COALESCE((SELECT om.offer FROM offer_msgs om WHERE om.p8 = s.p8 AND om.at < s.at
                                      AND om.at >= s.at - MAKE_INTERVAL(days => :days) ORDER BY om.at DESC LIMIT 1),
                                  'Solo código, sin mensaje') AS offer,
                         s.amount, s.p8, s.code
                    FROM classified s WHERE s.origin = 'REMARKETING'
                ), sold_by AS (
                  SELECT offer, COUNT(*) AS sales, COALESCE(SUM(amount), 0) AS amount, COUNT(DISTINCT p8) AS buyers,
                         COUNT(*) FILTER (WHERE code) AS with_code
                    FROM sold GROUP BY 1
                )
                SELECT COALESCE(a.offer, b.offer) AS offer, COALESCE(a.messages, 0) AS messages, COALESCE(a.reached, 0) AS reached,
                       COALESCE(a.read, 0) AS read, COALESCE(b.sales, 0) AS sales, COALESCE(b.buyers, 0) AS buyers,
                       COALESCE(b.amount, 0) AS amount, COALESCE(b.with_code, 0) AS with_code
                  FROM sent a FULL JOIN sold_by b ON b.offer = a.offer
                 ORDER BY COALESCE(b.amount, 0) DESC, COALESCE(a.reached, 0) DESC
                """.formatted(P8, LOCAL, OFFERS, NOT_TEST), p))));

        blocks.put("remarketingFunnel", async(executor, () -> safe("embudo de remarketing", () -> named.queryForMap("""
                WITH allsales AS (%1$s), t AS (
                  SELECT m.contact_id, %2$s AS p8, MIN(COALESCE(m.sent_at, m.created_at)) AS first_at,
                         MIN(%3$s) AS first_local,
                         BOOL_OR(m.status = 'LEIDO') AS was_read, BOOL_OR(m.status IN ('ENTREGADO', 'LEIDO')) AS was_delivered
                    FROM wa_message m JOIN wa_contact c ON c.id = m.contact_id
                   WHERE m.direction = 'OUT' AND m.purpose IN %4$s AND m.status IN ('ENVIADO', 'ENTREGADO', 'LEIDO')
                     AND COALESCE(m.sent_at, m.created_at) >= :fromSrv AND COALESCE(m.sent_at, m.created_at) < :toSrv AND %5$s
                   GROUP BY m.contact_id, c.phone, c.customer_phone
                ), f AS (
                  SELECT t.*, (t.first_local <= CAST(:now AS TIMESTAMP) - MAKE_INTERVAL(days => :days)) AS matured,
                         EXISTS (SELECT 1 FROM wa_message i WHERE i.contact_id = t.contact_id AND i.direction = 'IN'
                                    AND i.created_at > t.first_at AND i.created_at <= t.first_at + MAKE_INTERVAL(days => :days)) AS replied,
                         EXISTS (SELECT 1 FROM allsales a WHERE LENGTH(t.p8) = 8 AND a.p8 = t.p8 AND a.at > t.first_local
                                    AND a.at <= t.first_local + MAKE_INTERVAL(days => :days)) AS bought
                    FROM t
                )
                SELECT COUNT(*) AS reached_all, COUNT(*) FILTER (WHERE bought) AS bought_all,
                       COUNT(*) FILTER (WHERE matured) AS reached,
                       COUNT(*) FILTER (WHERE matured AND was_delivered) AS delivered,
                       COUNT(*) FILTER (WHERE matured AND was_read) AS read,
                       COUNT(*) FILTER (WHERE matured AND replied) AS replied,
                       COUNT(*) FILTER (WHERE matured AND bought) AS bought
                  FROM f
                """.formatted(ALL_SALES, P8, LOCAL, OFFERS, NOT_TEST), p))));

        blocks.put("chatFunnel", async(executor, () -> safe("embudo del chat", () -> named.queryForMap("""
                WITH allsales AS (%1$s), w AS (
                  SELECT m.contact_id, %2$s AS p8, MIN(m.created_at) AS first_at
                    FROM wa_message m JOIN wa_contact c ON c.id = m.contact_id
                   WHERE m.direction = 'IN' AND m.created_at >= :fromSrv
                     AND m.created_at < :toSrv AND %3$s
                   GROUP BY m.contact_id, c.phone, c.customer_phone
                ), f AS (
                  SELECT w.contact_id,
                         EXISTS (SELECT 1 FROM wa_message o WHERE o.contact_id = w.contact_id AND o.direction = 'OUT'
                                    AND o.created_at >= w.first_at AND o.purpose IN ('CHATBOT', 'MANUAL', 'ASESORA_APP')) AS answered,
                         EXISTS (SELECT 1 FROM wa_message o WHERE o.contact_id = w.contact_id AND o.direction = 'OUT'
                                    AND o.created_at >= w.first_at AND o.msg_type IN ('IMAGE', 'INTERACTIVE')) AS saw_products,
                         EXISTS (SELECT 1 FROM wa_order r WHERE r.contact_id = w.contact_id AND r.created_at >= w.first_at) AS ordered,
                         (EXISTS (SELECT 1 FROM wa_order r WHERE r.contact_id = w.contact_id AND r.created_at >= w.first_at
                                     AND r.status = 'VENTA_CREADA')
                          OR EXISTS (SELECT 1 FROM allsales a WHERE LENGTH(w.p8) = 8 AND a.p8 = w.p8
                                        AND a.at >= w.first_at + MAKE_INTERVAL(hours => :tz)
                                        AND a.at <= w.first_at + MAKE_INTERVAL(hours => :tz) + MAKE_INTERVAL(days => :days))) AS bought
                    FROM w
                )
                SELECT COUNT(*) AS wrote, COUNT(*) FILTER (WHERE answered) AS answered,
                       COUNT(*) FILTER (WHERE saw_products) AS saw_products,
                       COUNT(*) FILTER (WHERE ordered) AS ordered, COUNT(*) FILTER (WHERE bought) AS bought
                  FROM f
                """.formatted(ALL_SALES, P8, NOT_TEST), p))));

        blocks.put("attention", async(executor, () -> safe("atención", () -> {
            Map<String, Object> a = named.queryForMap("""
                    WITH seq AS (
                      SELECT m.id, m.contact_id, m.direction, m.created_at,
                             LAG(m.direction) OVER (PARTITION BY m.contact_id ORDER BY m.created_at, m.id) AS prev_dir
                        FROM wa_message m JOIN wa_contact c ON c.id = m.contact_id
                       WHERE m.created_at >= CAST(:fromSrv AS TIMESTAMP) - INTERVAL '1 day'
                         AND m.created_at < :toSrv AND %1$s
                         AND (m.direction = 'IN' OR m.purpose IN ('CHATBOT', 'MANUAL', 'ASESORA_APP'))
                    ), turns AS (
                      SELECT s.contact_id, s.created_at,
                             (SELECT MIN(o.created_at) FROM wa_message o WHERE o.contact_id = s.contact_id AND o.direction = 'OUT'
                                 AND o.purpose IN ('CHATBOT', 'MANUAL', 'ASESORA_APP') AND o.created_at >= s.created_at) AS answered_at
                        FROM seq s
                       WHERE s.direction = 'IN' AND s.prev_dir IS DISTINCT FROM 'IN'
                         AND s.created_at + MAKE_INTERVAL(hours => :tz) >= :from
                    ), timed AS (
                      SELECT t.*, EXTRACT(EPOCH FROM (answered_at - created_at)) / 60.0 AS minutes FROM turns t
                    )
                    SELECT COUNT(*) AS turns, COUNT(answered_at) AS answered,
                           PERCENTILE_CONT(0.5) WITHIN GROUP (ORDER BY minutes) AS median_minutes,
                           PERCENTILE_CONT(0.9) WITHIN GROUP (ORDER BY minutes) AS p90_minutes,
                           COUNT(*) FILTER (WHERE minutes <= 5) AS within_5,
                           COUNT(*) FILTER (WHERE minutes > 60) AS over_60
                      FROM timed
                    """.formatted(NOT_TEST), p);
            a.putAll(named.queryForMap("""
                    SELECT COUNT(*) AS waiting,
                           COUNT(*) FILTER (WHERE last_in < %1$s - INTERVAL '1 hour') AS waiting_over_1h,
                           EXTRACT(EPOCH FROM (%1$s - MIN(last_in))) / 60.0 AS oldest_minutes
                      FROM (SELECT m.contact_id, MAX(m.created_at) FILTER (WHERE m.direction = 'IN') AS last_in,
                                   MAX(m.created_at) FILTER (WHERE m.direction = 'OUT') AS last_out
                              FROM wa_message m JOIN wa_contact c ON c.id = m.contact_id
                             WHERE m.created_at >= %1$s - INTERVAL '7 days' AND c.blocked_at IS NULL AND %2$s
                               AND COALESCE(m.msg_type, '') NOT IN ('REACTION', 'STICKER')
                             GROUP BY m.contact_id) x
                     WHERE last_in IS NOT NULL AND (last_out IS NULL OR last_in > last_out)
                    """.formatted(NOW_SERVER, NOT_TEST), p));
            return a;
        })));

        blocks.put("pendingOrders", async(executor, () -> safe("pedidos por confirmar", () -> named.queryForMap("""
                SELECT COUNT(*) AS pending, COALESCE(SUM(total), 0) AS amount,
                       COUNT(*) FILTER (WHERE created_at < %1$s - INTERVAL '24 hours') AS stale,
                       COALESCE(SUM(total) FILTER (WHERE created_at < %1$s - INTERVAL '24 hours'), 0) AS stale_amount,
                       EXTRACT(EPOCH FROM (%1$s - MIN(created_at))) / 3600.0 AS oldest_hours
                  FROM wa_order WHERE status = 'BORRADOR' AND (:includeTest OR NOT COALESCE(test_mode, FALSE))
                """.formatted(NOW_SERVER), p))));

        if (ads) {
            blocks.put("ads", async(executor, () -> safe("anuncios", () -> named.queryForList("""
                    WITH hits AS (
                      SELECT h.ad_id, h.contact_id, MIN(h.created_at) AS first_at
                        FROM wa_ad_hit h JOIN wa_contact c ON c.id = h.contact_id
                       WHERE h.created_at + MAKE_INTERVAL(hours => :tz) >= :from
                         AND h.created_at + MAKE_INTERVAL(hours => :tz) < :to AND %s
                       GROUP BY h.ad_id, h.contact_id
                    )
                    SELECT a.id, COALESCE(NULLIF(a.headline, ''), NULLIF(LEFT(a.body, 80), ''), a.source_id) AS name,
                           a.platform, a.image_url, COUNT(DISTINCT h.contact_id) AS chats,
                           COUNT(DISTINCT w.id) AS orders,
                           COUNT(DISTINCT w.id) FILTER (WHERE w.status = 'VENTA_CREADA') AS sales,
                           COALESCE(SUM(w.total) FILTER (WHERE w.status = 'VENTA_CREADA'), 0) AS amount
                      FROM hits h JOIN wa_ad a ON a.id = h.ad_id
                      LEFT JOIN wa_order w ON w.contact_id = h.contact_id AND w.created_at >= h.first_at
                           AND w.created_at <= h.first_at + MAKE_INTERVAL(days => :days) AND w.status <> 'DESCARTADO'
                     GROUP BY a.id, a.headline, a.body, a.source_id, a.platform, a.image_url
                     ORDER BY amount DESC, chats DESC LIMIT 30
                    """.formatted(NOT_TEST), p))));
        }
        blocks.forEach((key, block) -> out.put(key, block.join()));
        return out;
    }

    private static CompletableFuture<Object> async(Executor executor, Supplier<Object> query) {
        return CompletableFuture.supplyAsync(query, executor);
    }
}
