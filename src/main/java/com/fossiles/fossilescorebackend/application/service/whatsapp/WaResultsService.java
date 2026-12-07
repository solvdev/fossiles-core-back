package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Pestaña «Resultados»: cuánto vende lo que se manda por WhatsApp y cuánto cuesta la IA.
 * <p><b>Ventas generadas</b>: una venta (kiosco o en línea) cuenta para un tipo de mensaje si el mismo celular (últimos 8
 * dígitos) compró dentro de los N días (RESULTS_ATTRIBUTION_DAYS) después del primer mensaje de ese tipo que recibió en
 * el período. Una misma venta puede contar en más de un tipo (p. ej. factura y oferta); el total no la repite.</p>
 * <p>Embudo por tipo: enviados → leídos → respondieron (escribió dentro de los N días) → compraron → monto.</p>
 */
@Service
@RequiredArgsConstructor
public class WaResultsService {

    private final JdbcTemplate jdbc;
    private final WaSettingsService settings;
    private final WaAccessGuard guard;

    /** Mensajes a clientes que salieron por WhatsApp en el período, con el primer envío de cada tipo por contacto. */
    private static final String TOUCHES = """
            touches AS (
              SELECT m.contact_id, m.purpose, COALESCE(m.campaign_id, 0) AS campaign_id,
                     MIN(COALESCE(m.sent_at, m.created_at)) AS first_at,
                     BOOL_OR(m.status = 'LEIDO') AS was_read,
                     RIGHT(CASE WHEN c.phone LIKE 'fb:%' OR c.phone LIKE 'ig:%' THEN c.customer_phone ELSE c.phone END, 8) AS p8
                FROM wa_message m JOIN wa_contact c ON c.id = m.contact_id
               WHERE m.direction = 'OUT' AND m.purpose IN ('FACTURA', 'REMARKETING', 'CAMPANA', 'CHATBOT', 'MANUAL', 'ASESORA_APP')
                 AND m.status IN ('ENVIADO', 'ENTREGADO', 'LEIDO')
                 AND COALESCE(m.sent_at, m.created_at) >= :from AND COALESCE(m.sent_at, m.created_at) < :to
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
                     t.first_at
                FROM touches t JOIN sales s ON s.p8 = t.p8 AND LENGTH(t.p8) = 8
                 AND s.at > t.first_at AND s.at <= t.first_at + MAKE_INTERVAL(days => :days)
            )
            """;

    public Map<String, Object> results(LocalDate from, LocalDate to, Integer days, boolean includeTest) throws BusinessException {
        guard.assertCanView();
        Map<String, Object> out = new LinkedHashMap<>();
        if (!settings.tablesReady()) {
            out.put("tablesReady", false);
            return out;
        }
        LocalDate end = to == null ? LocalDate.now() : to;
        LocalDate start = from == null ? end.minusDays(29) : from;
        if (start.isAfter(end)) {
            throw new BusinessException("La fecha inicial es posterior a la final.");
        }
        int window = days != null && days > 0 ? Math.min(days, 90)
                : Math.max(1, Math.min(90, settings.getInt(WaSettingsService.RESULTS_ATTRIBUTION_DAYS, 14)));
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(jdbc);
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("from", Timestamp.valueOf(start.atStartOfDay()))
                .addValue("to", Timestamp.valueOf(end.plusDays(1).atStartOfDay()))
                .addValue("days", window)
                .addValue("includeTest", includeTest);

        out.put("tablesReady", true);
        out.put("from", start.toString());
        out.put("to", end.toString());
        out.put("days", window);
        out.put("includeTest", includeTest);

        out.put("funnel", named.queryForList("WITH " + TOUCHES + """
                , replied AS (
                  SELECT DISTINCT t.purpose, t.contact_id FROM touches t
                   WHERE EXISTS (SELECT 1 FROM wa_message i WHERE i.contact_id = t.contact_id AND i.direction = 'IN'
                                  AND i.created_at > t.first_at AND i.created_at <= t.first_at + MAKE_INTERVAL(days => :days))
                ), per_purpose_sales AS (
                  SELECT DISTINCT purpose, contact_id, channel, sale_id, amount FROM matched
                )
                SELECT t.purpose,
                       COUNT(DISTINCT t.contact_id) AS reached,
                       COUNT(DISTINCT t.contact_id) FILTER (WHERE t.was_read) AS read,
                       (SELECT COUNT(*) FROM replied r WHERE r.purpose = t.purpose) AS replied,
                       (SELECT COUNT(DISTINCT s.contact_id) FROM per_purpose_sales s WHERE s.purpose = t.purpose) AS buyers,
                       (SELECT COUNT(*) FROM per_purpose_sales s WHERE s.purpose = t.purpose) AS sales,
                       (SELECT COALESCE(SUM(s.amount), 0) FROM per_purpose_sales s WHERE s.purpose = t.purpose) AS amount
                  FROM touches t GROUP BY t.purpose ORDER BY t.purpose
                """, p));

        out.put("totals", named.queryForMap("WITH " + TOUCHES + """
                , uniq AS (SELECT DISTINCT channel, sale_id, amount, contact_id FROM matched)
                SELECT (SELECT COUNT(DISTINCT contact_id) FROM touches) AS reached,
                       COUNT(*) AS sales,
                       COUNT(DISTINCT contact_id) AS buyers,
                       COALESCE(SUM(amount), 0) AS amount,
                       COUNT(*) FILTER (WHERE channel = 'KIOSCO') AS kiosk_sales,
                       COALESCE(SUM(amount) FILTER (WHERE channel = 'KIOSCO'), 0) AS kiosk_amount,
                       COUNT(*) FILTER (WHERE channel = 'EN_LINEA') AS online_sales,
                       COALESCE(SUM(amount) FILTER (WHERE channel = 'EN_LINEA'), 0) AS online_amount
                  FROM uniq
                """, p));

        out.put("campaigns", named.queryForList("WITH " + TOUCHES + """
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
                """, p));

        out.put("recentSales", named.queryForList("WITH " + TOUCHES + """
                SELECT m.channel, m.sale_id, m.sale_ref, m.at, m.amount, m.contact_id, c.name, c.phone,
                       STRING_AGG(DISTINCT m.purpose, ',') AS purposes,
                       MIN(EXTRACT(EPOCH FROM (m.at - m.first_at)) / 86400.0) AS days_after
                  FROM matched m JOIN wa_contact c ON c.id = m.contact_id
                 GROUP BY m.channel, m.sale_id, m.sale_ref, m.at, m.amount, m.contact_id, c.name, c.phone
                 ORDER BY m.at DESC LIMIT 60
                """, p));

        // Pedidos que tomó el bot y ya son venta en línea (no dependen del celular: vienen del propio chat).
        out.put("botOrders", named.queryForMap("""
                SELECT COUNT(*) FILTER (WHERE status = 'VENTA_CREADA') AS created,
                       COALESCE(SUM(total) FILTER (WHERE status = 'VENTA_CREADA'), 0) AS created_amount,
                       COUNT(*) FILTER (WHERE status = 'BORRADOR') AS pending,
                       COUNT(*) FILTER (WHERE status = 'DESCARTADO') AS discarded
                  FROM wa_order WHERE created_at >= :from AND created_at < :to AND (:includeTest OR NOT test_mode)
                """, p));

        out.put("ai", aiUsage(named, p));
        out.put("codes", codes(named, p));
        return out;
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
                           COUNT(DISTINCT r.warranty_id) AS customers,
                           COALESCE(SUM(r.sale_total), 0) AS sales_amount,
                           COALESCE(SUM(r.discount_amount), 0) AS discount_amount,
                           (SELECT COUNT(*) FROM wa_code_redemption x WHERE x.reverted_at IS NOT NULL
                              AND x.created_at >= :from AND x.created_at < :to) AS reverted
                      FROM wa_code_redemption r
                     WHERE r.reverted_at IS NULL AND r.created_at >= :from AND r.created_at < :to
                    """, p));
            c.put("byKiosk", named.queryForList("""
                    SELECT COALESCE(l.name, '—') AS kiosk, COUNT(*) AS used,
                           COALESCE(SUM(r.sale_total), 0) AS sales_amount, COALESCE(SUM(r.discount_amount), 0) AS discount_amount
                      FROM wa_code_redemption r
                      LEFT JOIN kiosk_sale s ON s.id = r.sale_id AND r.channel = 'KIOSCO'
                      LEFT JOIN locations l ON l.id = s.kiosk_location_id
                     WHERE r.reverted_at IS NULL AND r.created_at >= :from AND r.created_at < :to
                     GROUP BY COALESCE(l.name, '—') ORDER BY used DESC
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
                    SELECT r.code, r.sale_number, r.sale_total, r.discount_amount, r.created_at, r.reverted_at,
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
        ai.put("pricesSet", !settings.get(WaSettingsService.AI_PRICE_INPUT_PER_M).isBlank()
                && !settings.get(WaSettingsService.AI_PRICE_OUTPUT_PER_M).isBlank());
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
