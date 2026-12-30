package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * Pestaña «Resultados»: cuánto vende lo que se manda por WhatsApp y cuánto cuesta la IA.
 * <p><b>Ventas generadas</b>: una venta (kiosco o en línea) cuenta para un tipo de mensaje si el mismo celular (últimos 8
 * dígitos) compró dentro de los N días (RESULTS_ATTRIBUTION_DAYS) después del primer mensaje de ese tipo que recibió en
 * el período. Una misma venta puede contar en más de un tipo (p. ej. factura y oferta); el total no la repite.</p>
 * <p>Embudo por tipo: enviados → entregados → leídos → compraron → monto; las respuestas van aparte.</p>
 * <p><b>Horas</b>: las tablas de WhatsApp guardan la hora del servidor y las ventas la de Guatemala; todo se compara en
 * hora de Guatemala ({@code :tz} = horas a sumar a la hora del servidor).</p>
 * <p>La compra que sigue a una <b>factura</b> cuenta desde el día siguiente: así no entra la venta que se anula y se
 * vuelve a cobrar el mismo día. La línea base usa la misma regla.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaResultsService {

    private final JdbcTemplate jdbc;
    private final WaSettingsService settings;
    private final WaAccessGuard guard;
    private final WaAiUsageService aiUsage;
    private final WaOriginResultsService originResults;

    /** Mensajes a clientes que salieron por WhatsApp en el período, con el primer envío de cada tipo por contacto. */
    private static final String TOUCHES = """
            touches AS (
              SELECT m.contact_id, m.purpose, COALESCE(m.campaign_id, 0) AS campaign_id,
                     MIN(COALESCE(m.sent_at, m.created_at)) AS first_at,
                     MIN(COALESCE(m.sent_at, m.created_at)) + MAKE_INTERVAL(hours => :tz) AS first_local,
                     BOOL_OR(m.status = 'LEIDO') AS was_read,
                     BOOL_OR(m.status IN ('ENTREGADO', 'LEIDO')) AS was_delivered,
                     RIGHT(CASE WHEN c.phone LIKE 'fb:%' OR c.phone LIKE 'ig:%' THEN c.customer_phone ELSE c.phone END, 8) AS p8
                FROM wa_message m JOIN wa_contact c ON c.id = m.contact_id
               WHERE m.direction = 'OUT' AND m.purpose IN ('FACTURA', 'REMARKETING', 'CAMPANA', 'CHATBOT', 'MANUAL', 'ASESORA_APP')
                 AND m.status IN ('ENVIADO', 'ENTREGADO', 'LEIDO')
                 AND COALESCE(m.sent_at, m.created_at) >= :fromSrv
                 AND COALESCE(m.sent_at, m.created_at) < :toSrv
                 AND (:includeTest OR c.tags NOT LIKE '%,PRUEBA,%')
               GROUP BY m.contact_id, m.purpose, COALESCE(m.campaign_id, 0), c.phone, c.customer_phone
            ),
            sales AS (
              SELECT 'KIOSCO' AS channel, s.id AS sale_id, CAST(s.id AS VARCHAR) AS sale_ref,
                     COALESCE(s.sold_at, s.created_at, CAST(s.sale_date AS TIMESTAMP)) AS at,
                     COALESCE(s.total_amount, 0) AS amount,
                     RIGHT(REGEXP_REPLACE(s.phone, '\\D', '', 'g'), 8) AS p8
                FROM kiosk_sale s
               WHERE s.phone IS NOT NULL AND COALESCE(s.status, '') <> 'VOID'
                 AND (:includeTest OR NOT COALESCE(s.test_sale, FALSE))
                 AND s.sale_date >= CAST(:from AS DATE) AND s.sale_date <= CAST(:to AS DATE) + :days
              UNION ALL
              SELECT 'EN_LINEA', o.id, COALESCE(o.sale_number, CAST(o.id AS VARCHAR)),
                     COALESCE(o.created_at, CAST(o.sale_date AS TIMESTAMP)),
                     COALESCE(o.total_amount, 0),
                     RIGHT(REGEXP_REPLACE(o.phone, '\\D', '', 'g'), 8)
                FROM online_sale o
               WHERE o.phone IS NOT NULL AND COALESCE(o.status, '') NOT IN ('ANULADA', 'CANCELADO')
                 AND o.sale_date >= CAST(:from AS DATE) AND o.sale_date <= CAST(:to AS DATE) + :days
            ),
            matched AS (
              SELECT DISTINCT t.purpose, t.campaign_id, t.contact_id, s.channel, s.sale_id, s.sale_ref, s.at, s.amount,
                     t.first_local AS first_at,
                     (t.first_local <= CAST(:now AS TIMESTAMP) - MAKE_INTERVAL(days => :days)) AS matured
                FROM touches t JOIN sales s ON s.p8 = t.p8 AND LENGTH(t.p8) = 8
                 AND s.at > t.first_local AND s.at <= t.first_local + MAKE_INTERVAL(days => :days)
                 AND (t.purpose <> 'FACTURA' OR CAST(s.at AS DATE) > CAST(t.first_local AS DATE))
            )
            """;

    private static final ZoneId GUATEMALA = ZoneId.of("America/Guatemala");

    /** Totales sin repetir ventas; «matured» = contactos cuyo primer mensaje ya cumplió los N días. */
    private static final String TOTALS = "WITH " + TOUCHES + """
            , uniq AS (SELECT DISTINCT channel, sale_id, amount, contact_id FROM matched)
            SELECT (SELECT COUNT(DISTINCT contact_id) FROM touches) AS reached,
                   COUNT(*) AS sales,
                   COUNT(DISTINCT contact_id) AS buyers,
                   COALESCE(SUM(amount), 0) AS amount,
                   COUNT(*) FILTER (WHERE channel = 'KIOSCO') AS kiosk_sales,
                   COALESCE(SUM(amount) FILTER (WHERE channel = 'KIOSCO'), 0) AS kiosk_amount,
                   COUNT(*) FILTER (WHERE channel = 'EN_LINEA') AS online_sales,
                   COALESCE(SUM(amount) FILTER (WHERE channel = 'EN_LINEA'), 0) AS online_amount,
                   (SELECT COUNT(DISTINCT contact_id) FROM touches
                     WHERE first_local <= CAST(:now AS TIMESTAMP) - MAKE_INTERVAL(days => :days)) AS matured_reached,
                   (SELECT COUNT(DISTINCT contact_id) FROM matched WHERE matured) AS matured_buyers
              FROM uniq
            """;

    /** Ventas de kiosco del período (desde que el módulo empezó a enviar), para medir cuántas llevan celular. */
    private static final String KIOSK_SALES_SCOPE = """
              FROM kiosk_sale s JOIN locations l ON l.id = s.kiosk_location_id
              LEFT JOIN users u ON u.id = s.sold_by_user_id
             WHERE COALESCE(s.status, '') <> 'VOID' AND (:includeTest OR NOT COALESCE(s.test_sale, FALSE))
               AND s.sale_date >= CAST(:covFrom AS DATE) AND s.sale_date < CAST(:to AS DATE)
               AND (:allKiosks OR s.kiosk_location_id IN (:kioskIds))
            """;

    /** Horas a sumar a la hora del servidor para tener la de Guatemala (0 si el servidor ya está en esa zona). */
    private static int hoursToGuatemala() {
        Instant now = Instant.now();
        int gt = GUATEMALA.getRules().getOffset(now).getTotalSeconds();
        int server = ZoneId.systemDefault().getRules().getOffset(now).getTotalSeconds();
        return (gt - server) / 3600;
    }

    /** Un bloque nuevo que falle no debe tumbar toda la pestaña: queda en null y la pantalla lo omite. */
    private <T> T safe(String block, Supplier<T> query) {
        try {
            return query.get();
        } catch (Exception ex) {
            log.warn("Resultados de WhatsApp: no se pudo calcular «{}»: {}", block, ex.getMessage());
            return null;
        }
    }

    /**
     * Hilos para las consultas de esta pestaña. Son pocos a propósito: aunque varias personas la abran a la vez, la
     * pestaña nunca ocupa más de estas conexiones de la base.
     */
    private static final ExecutorService POOL = Executors.newFixedThreadPool(6, r -> {
        Thread t = new Thread(r, "wa-results");
        t.setDaemon(true);
        return t;
    });

    private static <T> CompletableFuture<T> async(Supplier<T> query) {
        return CompletableFuture.supplyAsync(query, POOL);
    }

    /** Espera un bloque; si falló, lanza el mismo error que habría lanzado corriendo en línea. */
    private static Object join(CompletableFuture<?> block) {
        try {
            return block.join();
        } catch (CompletionException ex) {
            if (ex.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw ex;
        }
    }

    private record CachedBaseline(long at, Map<String, Object> value) {
    }

    private final Map<Integer, CachedBaseline> baselines = new ConcurrentHashMap<>();

    /**
     * La línea base mira las ventas de los 180 días ANTERIORES al primer envío: ya no cambia, así que se calcula una
     * vez por hora (por cada ventana de días) en vez de recorrer todas las ventas cada vez que se abre la pestaña.
     */
    private Map<String, Object> baseline(int days, Supplier<Map<String, Object>> query) {
        CachedBaseline cached = baselines.get(days);
        if (cached == null || System.currentTimeMillis() - cached.at() > 3_600_000L) {
            cached = new CachedBaseline(System.currentTimeMillis(), query.get());
            baselines.put(days, cached);
        }
        return new LinkedHashMap<>(cached.value());
    }

    public Map<String, Object> results(LocalDate from, LocalDate to, Integer days, boolean includeTest) throws BusinessException {
        guard.assertCanView();
        Map<String, Object> out = new LinkedHashMap<>();
        if (!settings.tablesReady()) {
            out.put("tablesReady", false);
            return out;
        }
        LocalDate end = to == null ? LocalDate.now(GUATEMALA) : to;
        LocalDate start = from == null ? end.minusDays(29) : from;
        if (start.isAfter(end)) {
            throw new BusinessException("La fecha inicial es posterior a la final.");
        }
        int window = days != null && days > 0 ? Math.min(days, 90)
                : Math.max(1, Math.min(90, settings.getInt(WaSettingsService.RESULTS_ATTRIBUTION_DAYS, 14)));
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(jdbc);
        int tz = hoursToGuatemala();
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("from", Timestamp.valueOf(start.atStartOfDay()))
                .addValue("to", Timestamp.valueOf(end.plusDays(1).atStartOfDay()))
                // Los mismos límites en hora del servidor: se comparan directo contra la columna y así sirve el índice.
                .addValue("fromSrv", Timestamp.valueOf(start.atStartOfDay().minusHours(tz)))
                .addValue("toSrv", Timestamp.valueOf(end.plusDays(1).atStartOfDay().minusHours(tz)))
                .addValue("days", window)
                .addValue("tz", tz)
                .addValue("now", Timestamp.valueOf(LocalDateTime.now(GUATEMALA)))
                .addValue("includeTest", includeTest);

        out.put("tablesReady", true);
        out.put("from", start.toString());
        out.put("to", end.toString());
        out.put("days", window);
        out.put("includeTest", includeTest);

        // Cada bloque es una consulta independiente: se reparten entre varios hilos en vez de correr una tras otra, y
        // se juntan al final en el mismo orden de siempre.
        Map<String, CompletableFuture<?>> blocks = new LinkedHashMap<>();
        blocks.put("funnel", async(() -> named.queryForList("WITH " + TOUCHES + """
                , replied AS (
                  SELECT DISTINCT t.purpose, t.contact_id FROM touches t
                   WHERE EXISTS (SELECT 1 FROM wa_message i WHERE i.contact_id = t.contact_id AND i.direction = 'IN'
                                  AND i.created_at > t.first_at AND i.created_at <= t.first_at + MAKE_INTERVAL(days => :days))
                ), per_purpose_sales AS (
                  SELECT DISTINCT purpose, contact_id, channel, sale_id, amount FROM matched
                )
                SELECT t.purpose,
                       COUNT(DISTINCT t.contact_id) AS reached,
                       COUNT(DISTINCT t.contact_id) FILTER (WHERE t.was_delivered) AS delivered,
                       COUNT(DISTINCT t.contact_id) FILTER (WHERE t.was_read) AS read,
                       (SELECT COUNT(*) FROM replied r WHERE r.purpose = t.purpose) AS replied,
                       (SELECT COUNT(DISTINCT s.contact_id) FROM per_purpose_sales s WHERE s.purpose = t.purpose) AS buyers,
                       (SELECT COUNT(*) FROM per_purpose_sales s WHERE s.purpose = t.purpose) AS sales,
                       (SELECT COALESCE(SUM(s.amount), 0) FROM per_purpose_sales s WHERE s.purpose = t.purpose) AS amount
                  FROM touches t GROUP BY t.purpose ORDER BY t.purpose
                """, p)));

        blocks.put("totals", async(() -> named.queryForMap(TOTALS, p)));

        // Mismo cálculo en el período inmediatamente anterior, de igual duración, para comparar.
        long length = java.time.temporal.ChronoUnit.DAYS.between(start, end) + 1;
        MapSqlParameterSource prev = new MapSqlParameterSource(p.getValues())
                .addValue("from", Timestamp.valueOf(start.minusDays(length).atStartOfDay()))
                .addValue("to", Timestamp.valueOf(start.atStartOfDay()))
                .addValue("fromSrv", Timestamp.valueOf(start.minusDays(length).atStartOfDay().minusHours(tz)))
                .addValue("toSrv", Timestamp.valueOf(start.atStartOfDay().minusHours(tz)));
        blocks.put("previous", async(() -> {
            Map<String, Object> previous = safe("periodo anterior", () -> named.queryForMap(TOTALS, prev));
            if (previous != null) {
                previous.put("from", start.minusDays(length).toString());
                previous.put("to", start.minusDays(1).toString());
            }
            return previous;
        }));
        // Cada venta una sola vez y con un solo origen (remarketing, chat, página, anuncio, recompra). Se calcula al
        // final, en este hilo (reparte sus propias consultas); aquí solo se aparta su lugar en la respuesta.
        CompletableFuture<Object> byOrigin = new CompletableFuture<>();
        blocks.put("byOrigin", byOrigin);

        blocks.put("baseline", async(() -> safe("línea base", () -> baseline(window, () -> named.queryForMap("""
                WITH launch AS (
                  SELECT MIN(COALESCE(sent_at, created_at)) + MAKE_INTERVAL(hours => :tz) AS at
                    FROM wa_message WHERE direction = 'OUT' AND msg_type = 'TEMPLATE'
                ), ks AS (
                  SELECT RIGHT(REGEXP_REPLACE(s.phone, '\\D', '', 'g'), 8) AS p8,
                         COALESCE(s.sold_at, s.created_at, CAST(s.sale_date AS TIMESTAMP)) AS at
                    FROM kiosk_sale s
                   WHERE s.phone IS NOT NULL AND COALESCE(s.status, '') <> 'VOID' AND NOT COALESCE(s.test_sale, FALSE)
                ), allsales AS (
                  SELECT p8, at FROM ks
                  UNION ALL
                  SELECT RIGHT(REGEXP_REPLACE(o.phone, '\\D', '', 'g'), 8), COALESCE(o.created_at, CAST(o.sale_date AS TIMESTAMP))
                    FROM online_sale o WHERE o.phone IS NOT NULL AND COALESCE(o.status, '') NOT IN ('ANULADA', 'CANCELADO')
                ), firsts AS (
                  SELECT k.p8, MIN(k.at) AS first_at FROM ks k CROSS JOIN launch l
                   WHERE LENGTH(k.p8) = 8 AND k.at >= l.at - INTERVAL '180 days'
                     AND k.at < l.at - MAKE_INTERVAL(days => :days)
                   GROUP BY k.p8
                )
                SELECT COUNT(*) AS customers,
                       COUNT(*) FILTER (WHERE EXISTS (SELECT 1 FROM allsales a WHERE a.p8 = f.p8
                            AND CAST(a.at AS DATE) > CAST(f.first_at AS DATE)
                            AND a.at <= f.first_at + MAKE_INTERVAL(days => :days))) AS repeat_buyers,
                       (SELECT CAST(at AS DATE) FROM launch) AS launch_date
                  FROM firsts f
                """, p)))));

        blocks.put("coverage", async(() -> safe("cobertura", () -> coverage(named, p, start))));
        blocks.put("health", async(() -> safe("salud del envío", () -> health(named, p))));
        blocks.put("daily", async(() -> safe("tendencia", () -> named.queryForList("WITH " + TOUCHES + """
                , d AS (SELECT CAST(g AS DATE) AS day
                          FROM GENERATE_SERIES(CAST(:from AS DATE), CAST(:to AS DATE) - 1, INTERVAL '1 day') g)
                , msg AS (SELECT CAST(COALESCE(m.sent_at, m.created_at) + MAKE_INTERVAL(hours => :tz) AS DATE) AS day,
                                 COUNT(*) AS n
                            FROM wa_message m LEFT JOIN wa_contact c ON c.id = m.contact_id
                           WHERE m.direction = 'OUT' AND m.msg_type = 'TEMPLATE'
                             AND m.status IN ('ENVIADO', 'ENTREGADO', 'LEIDO')
                             AND COALESCE(m.sent_at, m.created_at) >= :fromSrv
                             AND COALESCE(m.sent_at, m.created_at) < :toSrv
                             AND (:includeTest OR c.tags IS NULL OR c.tags NOT LIKE '%,PRUEBA,%')
                           GROUP BY 1)
                , sl AS (SELECT CAST(at AS DATE) AS day, COUNT(*) AS sales, SUM(amount) AS amount
                           FROM (SELECT DISTINCT channel, sale_id, amount, at FROM matched) u GROUP BY 1)
                SELECT d.day, COALESCE(msg.n, 0) AS messages, COALESCE(sl.sales, 0) AS sales,
                       COALESCE(sl.amount, 0) AS amount
                  FROM d LEFT JOIN msg ON msg.day = d.day LEFT JOIN sl ON sl.day = d.day ORDER BY d.day
                """, p))));

        blocks.put("campaigns", async(() -> named.queryForList("WITH " + TOUCHES + """
                , per_campaign AS (SELECT DISTINCT campaign_id, contact_id, channel, sale_id, amount FROM matched
                                    WHERE purpose = 'CAMPANA')
                SELECT t.campaign_id, COALESCE(cp.name, 'Campaña #' || t.campaign_id) AS name, cp.launched_at,
                       COUNT(DISTINCT t.contact_id) AS reached,
                       COUNT(DISTINCT t.contact_id) FILTER (WHERE t.was_read) AS read,
                       (SELECT COUNT(DISTINCT s.contact_id) FROM per_campaign s WHERE s.campaign_id = t.campaign_id) AS buyers,
                       (SELECT COUNT(*) FROM per_campaign s WHERE s.campaign_id = t.campaign_id) AS sales,
                       (SELECT COALESCE(SUM(s.amount), 0) FROM per_campaign s WHERE s.campaign_id = t.campaign_id) AS amount
                  FROM touches t LEFT JOIN wa_campaign cp ON cp.id = t.campaign_id
                 WHERE t.purpose = 'CAMPANA'
                 GROUP BY t.campaign_id, cp.name, cp.launched_at ORDER BY cp.launched_at DESC NULLS LAST
                """, p)));

        blocks.put("recentSales", async(() -> named.queryForList("WITH " + TOUCHES + """
                SELECT m.channel, m.sale_id, m.sale_ref, m.at, m.amount, m.contact_id, c.name, c.phone,
                       STRING_AGG(DISTINCT m.purpose, ',') AS purposes,
                       MIN(EXTRACT(EPOCH FROM (m.at - m.first_at)) / 86400.0) AS days_after
                  FROM matched m JOIN wa_contact c ON c.id = m.contact_id
                 GROUP BY m.channel, m.sale_id, m.sale_ref, m.at, m.amount, m.contact_id, c.name, c.phone
                 ORDER BY m.at DESC LIMIT 60
                """, p)));

        // Pedidos que tomó el bot y ya son venta en línea (no dependen del celular: vienen del propio chat).
        blocks.put("botOrders", async(() -> named.queryForMap("""
                SELECT COUNT(*) FILTER (WHERE status = 'VENTA_CREADA') AS created,
                       COALESCE(SUM(total) FILTER (WHERE status = 'VENTA_CREADA'), 0) AS created_amount,
                       COUNT(*) FILTER (WHERE status = 'BORRADOR') AS pending,
                       COUNT(*) FILTER (WHERE status = 'DESCARTADO') AS discarded
                  FROM wa_order w WHERE created_at >= :from AND created_at < :to AND (:includeTest OR NOT test_mode)
                   AND COALESCE(TO_JSONB(w) ->> 'source', 'BOT') = 'BOT'
                """, p)));

        blocks.put("chatSales", async(() -> safe("ventas desde el chat", () -> chatSales(named, p))));

        blocks.put("ai", async(() -> aiUsage(named, p)));
        blocks.put("codes", async(() -> codes(named, p)));

        byOrigin.complete(safe("por origen", () -> originResults.build(named, p, prev, POOL)));
        for (Map.Entry<String, CompletableFuture<?>> block : blocks.entrySet()) {
            out.put(block.getKey(), join(block.getValue()));
        }
        return out;
    }

    /**
     * Cuántas ventas de kiosco llevan celular (sin celular no sale ningún mensaje), por kiosco y por quien cobró. Solo
     * los kioscos habilitados y solo desde el primer envío del módulo: antes no había nada que enviar.
     */
    private Map<String, Object> coverage(NamedParameterJdbcTemplate named, MapSqlParameterSource p, LocalDate start) {
        List<Long> kioskIds = new ArrayList<>();
        for (String part : settings.get(WaSettingsService.KIOSK_PILOT_IDS).split(",")) {
            try {
                kioskIds.add(Long.parseLong(part.trim()));
            } catch (NumberFormatException ignored) {
                // vacío o mal escrito: se salta
            }
        }
        java.sql.Date launch = named.queryForObject("""
                SELECT CAST(MIN(COALESCE(sent_at, created_at)) + MAKE_INTERVAL(hours => :tz) AS DATE)
                  FROM wa_message WHERE direction = 'OUT' AND purpose = 'FACTURA'
                """, p, java.sql.Date.class);
        LocalDate covFrom = launch != null && launch.toLocalDate().isAfter(start) ? launch.toLocalDate() : start;
        MapSqlParameterSource cp = new MapSqlParameterSource(p.getValues())
                .addValue("covFrom", java.sql.Date.valueOf(covFrom))
                .addValue("allKiosks", kioskIds.isEmpty())
                .addValue("kioskIds", kioskIds.isEmpty() ? List.of(-1L) : kioskIds);
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("from", covFrom.toString());
        c.put("allKiosks", kioskIds.isEmpty());
        c.put("byKiosk", named.queryForList("""
                SELECT l.id AS kiosk_id, l.name AS kiosk, COUNT(*) AS sales,
                       COUNT(*) FILTER (WHERE COALESCE(TRIM(s.phone), '') <> '') AS with_phone,
                       COUNT(*) FILTER (WHERE EXISTS (SELECT 1 FROM wa_message m WHERE m.source_type = 'KIOSK_SALE'
                            AND m.source_id = s.id AND m.purpose = 'FACTURA'
                            AND m.status IN ('ENVIADO', 'ENTREGADO', 'LEIDO'))) AS invoices_sent
                """ + KIOSK_SALES_SCOPE + " GROUP BY l.id, l.name ORDER BY sales DESC", cp));
        c.put("byCashier", named.queryForList("""
                SELECT COALESCE(NULLIF(TRIM(CONCAT(u.first_name, ' ', u.last_name)), ''), u.username, '—') AS cashier,
                       l.name AS kiosk, COUNT(*) AS sales,
                       COUNT(*) FILTER (WHERE COALESCE(TRIM(s.phone), '') <> '') AS with_phone
                """ + KIOSK_SALES_SCOPE + " GROUP BY 1, 2 ORDER BY sales DESC LIMIT 30", cp));
        return c;
    }

    /**
     * Salud del envío de plantillas (factura, oferta y campañas): enviados, entregados, leídos, fallidos, bajas y
     * bloqueos, y el costo estimado de Meta si hay precio por mensaje en Configuración.
     */
    private Map<String, Object> health(NamedParameterJdbcTemplate named, MapSqlParameterSource p) {
        Map<String, Object> h = new LinkedHashMap<>(named.queryForMap("""
                SELECT COUNT(*) FILTER (WHERE m.status IN ('ENVIADO', 'ENTREGADO', 'LEIDO')) AS sent,
                       COUNT(*) FILTER (WHERE m.status IN ('ENTREGADO', 'LEIDO')) AS delivered,
                       COUNT(*) FILTER (WHERE m.status = 'LEIDO') AS read,
                       COUNT(*) FILTER (WHERE m.status = 'FALLIDO') AS failed,
                       COUNT(*) FILTER (WHERE m.status = 'EN_COLA') AS queued,
                       COUNT(*) FILTER (WHERE m.status IN ('ENTREGADO', 'LEIDO') AND m.purpose = 'FACTURA') AS utility_delivered,
                       COUNT(*) FILTER (WHERE m.status IN ('ENTREGADO', 'LEIDO') AND m.purpose <> 'FACTURA') AS marketing_delivered
                  FROM wa_message m LEFT JOIN wa_contact c ON c.id = m.contact_id
                 WHERE m.direction = 'OUT' AND m.msg_type = 'TEMPLATE' AND m.purpose IN ('FACTURA', 'REMARKETING', 'CAMPANA')
                   AND COALESCE(m.sent_at, m.created_at) >= :fromSrv
                   AND COALESCE(m.sent_at, m.created_at) < :toSrv
                   AND (:includeTest OR c.tags IS NULL OR c.tags NOT LIKE '%,PRUEBA,%')
                """, p));
        h.putAll(named.queryForMap("""
                SELECT COUNT(*) FILTER (WHERE opt_out_at + MAKE_INTERVAL(hours => :tz) >= :from
                                          AND opt_out_at + MAKE_INTERVAL(hours => :tz) < :to) AS opt_outs,
                       COUNT(*) FILTER (WHERE blocked_at + MAKE_INTERVAL(hours => :tz) >= :from
                                          AND blocked_at + MAKE_INTERVAL(hours => :tz) < :to) AS blocked
                  FROM wa_contact
                """, p));
        h.put("errors", named.queryForList("""
                SELECT COALESCE(NULLIF(TRIM(m.error), ''), 'Sin detalle') AS error, COUNT(*) AS n
                  FROM wa_message m
                 WHERE m.direction = 'OUT' AND m.status = 'FALLIDO'
                   AND COALESCE(m.sent_at, m.created_at) >= :fromSrv
                   AND COALESCE(m.sent_at, m.created_at) < :toSrv
                 GROUP BY 1 ORDER BY n DESC LIMIT 5
                """, p));
        BigDecimal utility = price(WaSettingsService.MSG_PRICE_UTILITY_USD);
        BigDecimal marketing = price(WaSettingsService.MSG_PRICE_MARKETING_USD);
        h.put("pricesSet", utility != null && marketing != null);
        if (utility != null && marketing != null) {
            h.put("cost_usd", utility.multiply(BigDecimal.valueOf(((Number) h.get("utility_delivered")).longValue()))
                    .add(marketing.multiply(BigDecimal.valueOf(((Number) h.get("marketing_delivered")).longValue()))));
        }
        return h;
    }

    /**
     * Ventas que un asesor cerró desde Conversaciones: qué mensaje las originó (oferta, campaña, cumpleaños o ninguno),
     * cuántas llevan código y quién las cerró. No dependen del celular: quedan ligadas al chat.
     */
    private Map<String, Object> chatSales(NamedParameterJdbcTemplate named, MapSqlParameterSource p) {
        String scope = """
                  FROM wa_order w JOIN online_sale o ON o.id = w.online_sale_id
                  LEFT JOIN wa_contact c ON c.id = w.contact_id
                  LEFT JOIN users u ON u.id = w.created_by
                 WHERE w.source = 'ASESOR' AND COALESCE(o.status, '') NOT IN ('ANULADA', 'CANCELADO', 'DEVOLUCION')
                   AND w.created_at + MAKE_INTERVAL(hours => :tz) >= :from
                   AND w.created_at + MAKE_INTERVAL(hours => :tz) < :to
                   AND (:includeTest OR c.tags IS NULL OR c.tags NOT LIKE '%,PRUEBA,%')
                """;
        String measures = """
                COUNT(*) AS sales, COALESCE(SUM(o.total_amount), 0) AS amount,
                COUNT(w.customer_code) AS with_code, COALESCE(SUM(w.discount), 0) AS discount
                """;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("totals", named.queryForMap("SELECT " + measures + scope, p));
        out.put("byOrigin", named.queryForList("SELECT COALESCE(w.origin_purpose, 'NINGUNO') AS origin, " + measures + scope
                + " GROUP BY 1 ORDER BY sales DESC", p));
        out.put("byAdvisor", named.queryForList("SELECT COALESCE(NULLIF(TRIM(CONCAT(u.first_name, ' ', u.last_name)), ''), "
                + "u.username, '—') AS advisor, " + measures + scope + " GROUP BY 1 ORDER BY sales DESC", p));
        return out;
    }

    private BigDecimal price(String key) {
        try {
            String raw = settings.get(key).trim().replace(",", ".");
            return raw.isEmpty() ? null : new BigDecimal(raw);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * Código de cliente: emitidos contra usados, ventas y descuento que trajeron, por kiosco y por el mensaje que lo
     * recordó antes del uso (oferta «combina con», campaña o solo la factura).
     */
    private Map<String, Object> codes(NamedParameterJdbcTemplate named, MapSqlParameterSource p) {
        Map<String, Object> c = new LinkedHashMap<>();
        try {
            c.put("totals", named.queryForMap("""
                    SELECT (SELECT COUNT(*) FROM wa_warranty w WHERE w.code IS NOT NULL
                              AND w.created_at >= :from AND w.created_at < :to) AS issued,
                           COUNT(*) AS used,
                           COUNT(*) FILTER (WHERE COALESCE(r.reason, '') = 'REGISTRO') AS tracked,
                           COUNT(DISTINCT r.warranty_id) AS customers,
                           COALESCE(SUM(r.sale_total), 0) AS sales_amount,
                           COALESCE(SUM(r.discount_amount), 0) AS discount_amount,
                           (SELECT COUNT(*) FROM wa_code_redemption x WHERE x.reverted_at IS NOT NULL
                              AND x.created_at >= :from AND x.created_at < :to) AS reverted
                      FROM wa_code_redemption r
                     WHERE r.reverted_at IS NULL AND r.created_at >= :from AND r.created_at < :to
                    """, p));
            c.put("byKiosk", named.queryForList("""
                    SELECT CASE WHEN r.channel = 'EN_LINEA' AND o.social_network = 'WEB' THEN 'Página web'
                                WHEN r.channel = 'EN_LINEA' THEN 'Venta en línea'
                                ELSE COALESCE(l.name, '—') END AS kiosk, COUNT(*) AS used,
                           COALESCE(SUM(r.sale_total), 0) AS sales_amount, COALESCE(SUM(r.discount_amount), 0) AS discount_amount
                      FROM wa_code_redemption r
                      LEFT JOIN kiosk_sale s ON s.id = r.sale_id AND r.channel = 'KIOSCO'
                      LEFT JOIN online_sale o ON o.id = r.sale_id AND r.channel = 'EN_LINEA'
                      LEFT JOIN locations l ON l.id = s.kiosk_location_id
                     WHERE r.reverted_at IS NULL AND r.created_at >= :from AND r.created_at < :to
                     GROUP BY 1 ORDER BY used DESC
                    """, p));
            c.put("bySource", named.queryForList("""
                    SELECT src, COUNT(*) AS used, COALESCE(SUM(sale_total), 0) AS sales_amount,
                           COALESCE(SUM(discount_amount), 0) AS discount_amount
                      FROM (SELECT r.*, CASE
                                WHEN EXISTS (SELECT 1 FROM wa_message m WHERE m.source_type = 'KIOSK_SALE'
                                               AND m.source_id = w.kiosk_sale_id AND m.purpose = 'REMARKETING'
                                               AND m.status IN ('ENVIADO', 'ENTREGADO', 'LEIDO')
                                               AND COALESCE(m.sent_at, m.created_at) < r.created_at) THEN 'REMARKETING'
                                WHEN EXISTS (SELECT 1 FROM wa_message m WHERE m.contact_id = r.contact_id
                                               AND m.purpose = 'CAMPANA' AND m.status IN ('ENVIADO', 'ENTREGADO', 'LEIDO')
                                               AND COALESCE(m.sent_at, m.created_at) < r.created_at
                                               AND COALESCE(m.sent_at, m.created_at) >= r.created_at - MAKE_INTERVAL(days => :days))
                                     THEN 'CAMPANA'
                                ELSE 'FACTURA' END AS src
                              FROM wa_code_redemption r JOIN wa_warranty w ON w.id = r.warranty_id
                             WHERE r.reverted_at IS NULL AND r.created_at >= :from AND r.created_at < :to) x
                     GROUP BY src ORDER BY used DESC
                    """, p));
            c.put("recent", named.queryForList("""
                    SELECT r.code, r.sale_number, r.sale_total, r.discount_amount, r.created_at, r.reverted_at, r.reason,
                           w.customer_name, w.sale_number AS original_sale
                      FROM wa_code_redemption r JOIN wa_warranty w ON w.id = r.warranty_id
                     WHERE r.created_at >= :from AND r.created_at < :to
                     ORDER BY r.created_at DESC LIMIT 40
                    """, p));
            c.put("ready", true);
        } catch (Exception ex) {
            c.put("ready", false); // script 01 viejo: sin wa_code_redemption
        }
        return c;
    }

    private Map<String, Object> aiUsage(NamedParameterJdbcTemplate named, MapSqlParameterSource p) {
        Map<String, Object> ai = new LinkedHashMap<>();
        ai.put("pricesSet", aiUsage.priced(settings.get(WaSettingsService.AI_MODEL)));
        aiUsage.fillMissingCosts();
        ai.put("model", settings.get(WaSettingsService.AI_MODEL));
        try {
            ai.put("totals", named.queryForMap("""
                    SELECT COUNT(*) AS calls,
                           COUNT(*) FILTER (WHERE purpose = 'BOT') AS replies,
                           COUNT(DISTINCT contact_id) FILTER (WHERE purpose = 'BOT') AS conversations,
                           COALESCE(SUM(input_tokens), 0) AS input_tokens,
                           COALESCE(SUM(output_tokens), 0) AS output_tokens,
                           SUM(cost_usd) AS cost_usd,
                           SUM(cost_usd) FILTER (WHERE purpose = 'BOT') AS bot_cost_usd,
                           COUNT(*) FILTER (WHERE cost_usd IS NULL) AS without_price
                      FROM wa_ai_usage WHERE created_at >= :from AND created_at < :to
                    """, p));
            ai.put("byDay", named.queryForList("""
                    SELECT CAST(created_at AS DATE) AS day,
                           COUNT(*) FILTER (WHERE purpose = 'BOT') AS replies,
                           COUNT(DISTINCT contact_id) FILTER (WHERE purpose = 'BOT') AS conversations,
                           SUM(input_tokens) AS input_tokens, SUM(output_tokens) AS output_tokens, SUM(cost_usd) AS cost_usd
                      FROM wa_ai_usage WHERE created_at >= :from AND created_at < :to
                     GROUP BY CAST(created_at AS DATE) ORDER BY day
                    """, p));
            ai.put("byMonth", jdbc.queryForList("""
                    SELECT TO_CHAR(created_at, 'YYYY-MM') AS month,
                           COUNT(*) FILTER (WHERE purpose = 'BOT') AS replies,
                           COUNT(DISTINCT contact_id) FILTER (WHERE purpose = 'BOT') AS conversations,
                           SUM(input_tokens) AS input_tokens, SUM(output_tokens) AS output_tokens, SUM(cost_usd) AS cost_usd
                      FROM wa_ai_usage WHERE created_at >= DATE_TRUNC('month', CURRENT_DATE) - INTERVAL '11 months'
                     GROUP BY TO_CHAR(created_at, 'YYYY-MM') ORDER BY month
                    """));
            ai.put("byModel", named.queryForList("""
                    SELECT COALESCE(model, '—') AS model, purpose, COUNT(*) AS calls,
                           SUM(input_tokens) AS input_tokens, SUM(output_tokens) AS output_tokens, SUM(cost_usd) AS cost_usd,
                           COUNT(*) FILTER (WHERE NOT ok) AS failed
                      FROM wa_ai_usage WHERE created_at >= :from AND created_at < :to
                     GROUP BY COALESCE(model, '—'), purpose ORDER BY calls DESC
                    """, p));
            ai.put("ready", true);
        } catch (Exception ex) {
            ai.put("ready", false); // tabla wa_ai_usage sin crear (script 01 viejo)
        }
        return ai;
    }
}
