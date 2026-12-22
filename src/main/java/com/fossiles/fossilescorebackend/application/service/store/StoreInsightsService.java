package com.fossiles.fossilescorebackend.application.service.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Análisis de la página web para gerencia: qué vendió la página (dato de Core, el exacto), cuánta gente entró y de
 * dónde (Google Analytics) y, con las dos cosas, conclusiones en palabras simples. Solo lee. Si Analytics no está
 * conectado o falla, las ventas salen igual y se dice qué falta.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StoreInsightsService {

    private static final String VALID = "s.status NOT IN ('CANCELADO', 'ANULADA', 'DEVOLUCION')";
    private static final String STORE_SALES = " FROM store_order o JOIN online_sale s ON s.id = o.online_sale_id "
            + "WHERE s.created_at >= ? AND s.created_at < ? ";
    private static final long ANALYTICS_CACHE_MS = 10 * 60 * 1000L;
    private static final int MAX_DAYS = 400;

    private final JdbcTemplate jdbc;
    private final GoogleAnalyticsClient analytics;

    private record Cached(long at, Map<String, Object> value) {
    }

    private final Map<String, Cached> analyticsCache = new ConcurrentHashMap<>();

    public Map<String, Object> insights(LocalDate start, LocalDate end, boolean refresh) throws BusinessException {
        LocalDate to = end == null ? GuatemalaDateTime.now().toLocalDate() : end;
        LocalDate from = start == null ? to.minusDays(29) : start;
        if (from.isAfter(to)) {
            throw new BusinessException("La fecha inicial no puede ser mayor que la final.");
        }
        long days = ChronoUnit.DAYS.between(from, to) + 1;
        if (days > MAX_DAYS) {
            throw new BusinessException("El rango máximo es de " + MAX_DAYS + " días.");
        }
        LocalDate prevTo = from.minusDays(1);
        LocalDate prevFrom = prevTo.minusDays(days - 1);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("startDate", from.toString());
        out.put("endDate", to.toString());
        out.put("previousStartDate", prevFrom.toString());
        out.put("previousEndDate", prevTo.toString());

        Map<String, Object> sales = sales(from, to);
        Map<String, Object> previous = sales(prevFrom, prevTo);
        sales.put("previousOrders", previous.get("orders"));
        sales.put("previousRevenue", previous.get("revenue"));
        sales.put("previousAvgTicket", previous.get("avgTicket"));
        out.put("sales", sales);
        out.put("pipeline", pipeline(from, to));
        out.put("payment", payment(from, to));
        out.put("topProducts", topProducts(from, to));
        out.put("daily", daily(from, to));

        Map<String, Object> ga = analytics(from, to, prevFrom, prevTo, refresh);
        out.put("analytics", ga);
        out.put("insights", conclusions(out));
        return out;
    }

    // ─── Ventas de la página (Core) ─────────────────────────────────

    private Map<String, Object> sales(LocalDate from, LocalDate to) {
        Object[] range = range(from, to);
        Map<String, Object> row = jdbc.queryForMap("SELECT COUNT(*) AS n, COALESCE(SUM(s.total_amount), 0) AS total"
                + STORE_SALES + "AND " + VALID, range);
        int orders = number(row, "n").intValue();
        BigDecimal revenue = number(row, "total").setScale(2, RoundingMode.HALF_UP);
        Integer cancelled = jdbc.queryForObject("SELECT COUNT(*)" + STORE_SALES + "AND NOT (" + VALID + ")", Integer.class, range);
        // Cliente que vuelve: ya tenía otra venta en línea con el mismo teléfono antes de este pedido.
        Integer returning = jdbc.queryForObject("SELECT COUNT(*)" + STORE_SALES + "AND " + VALID
                + " AND TRIM(COALESCE(s.phone, '')) <> '' AND EXISTS (SELECT 1 FROM online_sale p WHERE p.id < s.id "
                + "AND p.phone = s.phone AND p.status NOT IN ('CANCELADO', 'ANULADA', 'DEVOLUCION'))", Integer.class, range);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("orders", orders);
        out.put("revenue", revenue);
        out.put("avgTicket", orders == 0 ? BigDecimal.ZERO : revenue.divide(BigDecimal.valueOf(orders), 2, RoundingMode.HALF_UP));
        out.put("cancelled", cancelled == null ? 0 : cancelled);
        out.put("returningCustomers", returning == null ? 0 : returning);
        out.put("newCustomers", orders - (returning == null ? 0 : returning));
        return out;
    }

    /** Lo que se quedó en el camino: sin terminar de pagar, por confirmar y descartados. */
    private Map<String, Object> pipeline(LocalDate from, LocalDate to) {
        Object[] range = range(from, to);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unpaid", 0);
        out.put("unpaidAmount", BigDecimal.ZERO);
        out.put("unpaidNotContacted", 0);
        out.put("pending", 0);
        out.put("pendingAmount", BigDecimal.ZERO);
        out.put("discarded", 0);
        try {
            Map<String, Object> row = jdbc.queryForMap("SELECT COUNT(*) AS n, COALESCE(SUM(a.total), 0) AS total, "
                    + "COALESCE(SUM(CASE WHEN a.contacted_at IS NULL THEN 1 ELSE 0 END), 0) AS waiting FROM store_abandoned a "
                    + "WHERE a.created_at >= ? AND a.created_at < ? "
                    + "AND NOT EXISTS (SELECT 1 FROM store_order o WHERE o.store_order_id = a.store_order_id)", range);
            out.put("unpaid", number(row, "n").intValue());
            out.put("unpaidAmount", number(row, "total").setScale(2, RoundingMode.HALF_UP));
            out.put("unpaidNotContacted", number(row, "waiting").intValue());
        } catch (Exception e) {
            log.debug("Análisis de la tienda: sin tabla de pedidos sin terminar: {}", e.getMessage());
        }
        try {
            // Por confirmar es lo que está esperando hoy, sin importar las fechas elegidas.
            Map<String, Object> row = jdbc.queryForMap("SELECT COUNT(*) AS n, COALESCE(SUM(total), 0) AS total "
                    + "FROM store_pending_order WHERE status = 'PENDIENTE'");
            out.put("pending", number(row, "n").intValue());
            out.put("pendingAmount", number(row, "total").setScale(2, RoundingMode.HALF_UP));
            out.put("discarded", jdbc.queryForObject("SELECT COUNT(*) FROM store_pending_order WHERE status = 'DESCARTADO' "
                    + "AND created_at >= ? AND created_at < ?", Integer.class, range));
        } catch (Exception e) {
            log.debug("Análisis de la tienda: sin tabla de pedidos por confirmar: {}", e.getMessage());
        }
        return out;
    }

    private List<Map<String, Object>> payment(LocalDate from, LocalDate to) {
        List<Map<String, Object>> rows = jdbc.query("SELECT COALESCE(s.payment_method, '') AS method, COUNT(*) AS n, "
                + "COALESCE(SUM(s.total_amount), 0) AS total" + STORE_SALES + "AND " + VALID
                + " GROUP BY COALESCE(s.payment_method, '') ORDER BY 3 DESC", (rs, i) -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("label", paymentLabel(rs.getString("method")));
            r.put("count", rs.getInt("n"));
            r.put("amount", rs.getBigDecimal("total"));
            return r;
        }, range(from, to));
        return withShare(rows, "count");
    }

    static String paymentLabel(String method) {
        String m = method == null ? "" : method.trim().toUpperCase(Locale.ROOT);
        if (m.contains("CONTRA")) {
            return "Contra entrega";
        }
        if (m.contains("TARJETA")) {
            return "Tarjeta";
        }
        if (m.isEmpty()) {
            return "Sin dato";
        }
        return m.substring(0, 1) + m.substring(1).toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    private List<Map<String, Object>> topProducts(LocalDate from, LocalDate to) {
        return jdbc.query("SELECT i.product_name AS name, SUM(i.quantity) AS units, COALESCE(SUM(i.subtotal), 0) AS total "
                + "FROM store_order o JOIN online_sale s ON s.id = o.online_sale_id JOIN online_sale_item i ON i.online_sale_id = s.id "
                + "WHERE s.created_at >= ? AND s.created_at < ? AND " + VALID
                + " GROUP BY i.product_name ORDER BY 2 DESC, 3 DESC LIMIT 8", (rs, i) -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("label", rs.getString("name"));
            r.put("count", rs.getBigDecimal("units") == null ? 0 : rs.getBigDecimal("units").intValue());
            r.put("amount", rs.getBigDecimal("total"));
            return r;
        }, range(from, to));
    }

    private List<Map<String, Object>> daily(LocalDate from, LocalDate to) {
        return jdbc.query("SELECT CAST(s.created_at AS DATE) AS d, COUNT(*) AS n, COALESCE(SUM(s.total_amount), 0) AS total"
                + STORE_SALES + "AND " + VALID + " GROUP BY CAST(s.created_at AS DATE) ORDER BY 1", (rs, i) -> {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("date", rs.getDate("d").toLocalDate().toString());
            r.put("orders", rs.getInt("n"));
            r.put("revenue", rs.getBigDecimal("total"));
            return r;
        }, range(from, to));
    }

    // ─── Visitas (Google Analytics) ─────────────────────────────────

    private Map<String, Object> analytics(LocalDate from, LocalDate to, LocalDate prevFrom, LocalDate prevTo, boolean refresh) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("serviceEmail", analytics.serviceEmail());
        String property = propertyId();
        if (property.isEmpty()) {
            out.put("status", "SIN_CONFIGURAR");
            out.put("detail", "Falta el ID de la propiedad de Google Analytics (Tienda en línea > Ajustes y descuentos).");
            return out;
        }
        String key = property + "|" + from + "|" + to;
        Cached cached = analyticsCache.get(key);
        if (!refresh && cached != null && System.currentTimeMillis() - cached.at() < ANALYTICS_CACHE_MS) {
            return cached.value();
        }
        List<String> totals = List.of("totalUsers", "sessions", "screenPageViews", "addToCarts", "checkouts", "ecommercePurchases");
        GoogleAnalyticsClient.Result r = analytics.batch(property, List.of(
                report(from, to, totals, null, 1),
                report(prevFrom, prevTo, List.of("totalUsers", "sessions"), null, 1),
                report(from, to, List.of("sessions"), "sessionDefaultChannelGroup", 8),
                report(from, to, List.of("sessions"), "deviceCategory", 4),
                report(from, to, List.of("screenPageViews"), "pageTitle", 8)));
        if (!r.ok()) {
            out.put("status", "ERROR");
            out.put("detail", r.error());
            return out;
        }
        JsonNode reports = r.json().path("reports");
        out.put("status", "OK");
        JsonNode now = reports.path(0).path("rows").path(0).path("metricValues");
        for (int i = 0; i < totals.size(); i++) {
            out.put(totals.get(i), now.path(i).path("value").asLong(0));
        }
        JsonNode before = reports.path(1).path("rows").path(0).path("metricValues");
        out.put("previousUsers", before.path(0).path("value").asLong(0));
        out.put("previousSessions", before.path(1).path("value").asLong(0));
        out.put("channels", withShare(rows(reports.path(2), true), "count"));
        out.put("devices", withShare(rows(reports.path(3), true), "count"));
        out.put("pages", rows(reports.path(4), false));
        analyticsCache.put(key, new Cached(System.currentTimeMillis(), out));
        return out;
    }

    private static Map<String, Object> report(LocalDate from, LocalDate to, List<String> metrics, String dimension, int limit) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("dateRanges", List.of(Map.of("startDate", from.toString(), "endDate", to.toString())));
        req.put("metrics", metrics.stream().map(m -> Map.of("name", m)).toList());
        if (dimension != null) {
            req.put("dimensions", List.of(Map.of("name", dimension)));
            req.put("orderBys", List.of(Map.of("metric", Map.of("metricName", metrics.get(0)), "desc", true)));
        }
        req.put("limit", limit);
        return req;
    }

    private static List<Map<String, Object>> rows(JsonNode report, boolean translate) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode row : report.path("rows")) {
            String label = row.path("dimensionValues").path(0).path("value").asText("");
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("label", translate ? channelLabel(label) : (label.isBlank() || "(not set)".equals(label) ? "Sin título" : label));
            r.put("count", row.path("metricValues").path(0).path("value").asLong(0));
            out.add(r);
        }
        return out;
    }

    /** Nombres de Google en palabras de aquí. */
    static String channelLabel(String value) {
        return switch (value == null ? "" : value.trim().toLowerCase(Locale.ROOT)) {
            case "direct" -> "Entran directo (escriben la dirección)";
            case "organic search" -> "Buscando en Google";
            case "organic social" -> "Redes sociales (publicaciones)";
            case "paid social" -> "Anuncios en redes sociales";
            case "paid search" -> "Anuncios en Google";
            case "referral" -> "Enlaces en otras páginas";
            case "email" -> "Correos";
            case "organic shopping", "paid shopping" -> "Google Shopping";
            case "organic video", "paid video" -> "Videos";
            case "display" -> "Anuncios de imagen";
            case "unassigned", "(not set)", "" -> "Sin identificar";
            case "mobile" -> "Teléfono";
            case "desktop" -> "Computadora";
            case "tablet" -> "Tableta";
            case "smart tv" -> "Televisor";
            default -> value.trim();
        };
    }

    private String propertyId() {
        try {
            List<String> rows = jdbc.queryForList("SELECT setting_value FROM store_setting WHERE setting_key = 'GA_PROPERTY_ID'", String.class);
            String v = rows.isEmpty() || rows.get(0) == null ? "" : rows.get(0).trim();
            return v.matches("\\d{6,15}") ? v : "";
        } catch (Exception e) {
            return "";
        }
    }

    // ─── Conclusiones ───────────────────────────────────────────────

    /** Frases cortas para decidir: cada una con su tono (good, warn, bad, info) y, si aplica, qué hacer. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> conclusions(Map<String, Object> data) {
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, Object> sales = (Map<String, Object>) data.get("sales");
        Map<String, Object> pipeline = (Map<String, Object>) data.get("pipeline");
        Map<String, Object> ga = (Map<String, Object>) data.get("analytics");
        int orders = ((Number) sales.get("orders")).intValue();
        BigDecimal revenue = (BigDecimal) sales.get("revenue");
        BigDecimal prevRevenue = (BigDecimal) sales.get("previousRevenue");

        if (orders == 0) {
            out.add(line("warn", "La página no vendió nada en estas fechas.",
                    "Revisa que el carrito esté encendido y que haya publicidad llevando gente a la página."));
        } else if (prevRevenue != null && prevRevenue.signum() > 0) {
            int change = revenue.subtract(prevRevenue).multiply(BigDecimal.valueOf(100)).divide(prevRevenue, 0, RoundingMode.HALF_UP).intValue();
            if (change >= 5) {
                out.add(line("good", "La página vendió " + money(revenue) + ", " + change + "% más que en el periodo anterior ("
                        + money(prevRevenue) + ").", null));
            } else if (change <= -5) {
                out.add(line("bad", "La página vendió " + money(revenue) + ", " + Math.abs(change) + "% menos que en el periodo anterior ("
                        + money(prevRevenue) + ").", "Revisa si bajó la publicidad o si faltan productos publicados."));
            } else {
                out.add(line("info", "La página vendió " + money(revenue) + ", casi igual que en el periodo anterior ("
                        + money(prevRevenue) + ").", null));
            }
        } else {
            out.add(line("info", "La página vendió " + money(revenue) + " en " + orders + (orders == 1 ? " pedido." : " pedidos."), null));
        }

        boolean hasVisits = "OK".equals(ga.get("status"));
        long users = hasVisits ? ((Number) ga.get("totalUsers")).longValue() : 0;
        if (hasVisits && users > 0) {
            double rate = orders * 100.0 / users;
            String each = "De cada 100 personas que entran, " + oneDecimal(rate) + " hacen un pedido";
            if (rate < 0.5) {
                out.add(line("bad", each + ". Es bajo.",
                        "La gente entra pero no compra: revisa precios, fotos y costo de envío en los productos más vistos."));
            } else if (rate < 1.5) {
                out.add(line("warn", each + ". Es normal para una tienda en línea, se puede mejorar.", null));
            } else {
                out.add(line("good", each + ". Es un buen resultado.", null));
            }
            long carts = ((Number) ga.get("addToCarts")).longValue();
            long checkouts = ((Number) ga.get("checkouts")).longValue();
            if (carts >= 10 && checkouts * 100 / carts < 40) {
                out.add(line("warn", "De " + carts + " veces que agregaron algo al carrito, solo " + checkouts + " llegaron a la pantalla de pago.",
                        "Mucha gente se va antes de pagar: puede ser el costo de envío o que el carrito pide demasiados datos."));
            }
            List<Map<String, Object>> channels = (List<Map<String, Object>>) ga.get("channels");
            if (channels != null && !channels.isEmpty()) {
                Map<String, Object> top = channels.get(0);
                out.add(line("info", "La mayor parte de las visitas llega por: " + top.get("label") + " ("
                        + top.get("sharePercent") + "% de las visitas).", null));
            }
            List<Map<String, Object>> devices = (List<Map<String, Object>>) ga.get("devices");
            if (devices != null) {
                devices.stream().filter(d -> "Teléfono".equals(d.get("label"))).findFirst().ifPresent(d -> {
                    if (((Number) d.get("sharePercent")).doubleValue() >= 60) {
                        out.add(line("info", d.get("sharePercent") + "% de la gente entra desde el teléfono.",
                                "Cualquier cambio en la página hay que revisarlo primero en teléfono."));
                    }
                });
            }
        } else if (hasVisits) {
            out.add(line("warn", "Google Analytics no registró visitas en estas fechas.",
                    "Revisa que el código G- esté puesto en Ajustes y descuentos."));
        }

        int unpaid = ((Number) pipeline.get("unpaid")).intValue();
        int waiting = ((Number) pipeline.get("unpaidNotContacted")).intValue();
        if (unpaid > 0) {
            out.add(line(waiting > 0 ? "warn" : "info", unpaid + (unpaid == 1 ? " cliente llegó" : " clientes llegaron")
                            + " a pagar y no terminaron: " + money((BigDecimal) pipeline.get("unpaidAmount")) + " que no entraron."
                            + (waiting > 0 ? " A " + waiting + " todavía no se les ha escrito." : " Ya se les escribió a todos."),
                    waiting > 0 ? "Mándales el WhatsApp desde Tienda en línea > Sin terminar." : null));
        }
        int pending = ((Number) pipeline.get("pending")).intValue();
        if (pending > 0) {
            out.add(line("warn", "Hay " + pending + (pending == 1 ? " pedido" : " pedidos") + " esperando confirmación ahora mismo ("
                    + money((BigDecimal) pipeline.get("pendingAmount")) + ").", "Confírmalos en Ventas Online para que no se enfríen."));
        }
        int lost = ((Number) sales.get("cancelled")).intValue() + ((Number) pipeline.get("discarded")).intValue();
        int attempts = orders + lost;
        if (lost > 0 && attempts >= 5 && lost * 100 / attempts >= 20) {
            out.add(line("bad", "De cada 10 pedidos que entran, " + Math.round(lost * 10.0 / attempts) + " se pierden (descartados, cancelados o anulados).",
                    "Revisa los motivos: si es por no contestar, conviene confirmar más rápido."));
        }
        int returning = ((Number) sales.get("returningCustomers")).intValue();
        if (orders >= 5) {
            int share = returning * 100 / orders;
            out.add(line("info", share + "% de los pedidos son de clientes que ya habían comprado en línea antes.",
                    share < 15 ? "Casi todos son clientes nuevos: vale la pena escribirles después para que vuelvan a comprar." : null));
        }
        List<Map<String, Object>> products = (List<Map<String, Object>>) data.get("topProducts");
        if (products != null && !products.isEmpty()) {
            Map<String, Object> top = products.get(0);
            out.add(line("info", "Lo más vendido en la página: " + top.get("label") + " (" + top.get("count") + " unidades).", null));
        }
        return out;
    }

    private static Map<String, Object> line(String tone, String text, String action) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tone", tone);
        m.put("text", text);
        if (action != null) {
            m.put("action", action);
        }
        return m;
    }

    // ─── Apoyo ──────────────────────────────────────────────────────

    /** Agrega a cada fila qué porcentaje del total representa (un decimal). */
    private static List<Map<String, Object>> withShare(List<Map<String, Object>> rows, String field) {
        double total = rows.stream().mapToDouble(r -> ((Number) r.get(field)).doubleValue()).sum();
        for (Map<String, Object> r : rows) {
            double share = total == 0 ? 0 : ((Number) r.get(field)).doubleValue() * 100 / total;
            r.put("sharePercent", BigDecimal.valueOf(share).setScale(1, RoundingMode.HALF_UP));
        }
        return rows;
    }

    private static Object[] range(LocalDate from, LocalDate to) {
        return new Object[]{Timestamp.valueOf(from.atStartOfDay()), Timestamp.valueOf(to.plusDays(1).atStartOfDay())};
    }

    /** H2 devuelve las columnas en mayúsculas y Postgres en minúsculas. */
    private static BigDecimal number(Map<String, Object> row, String column) {
        Object v = row.containsKey(column) ? row.get(column) : row.get(column.toUpperCase(Locale.ROOT));
        return v == null ? BigDecimal.ZERO : new BigDecimal(v.toString());
    }

    static String money(BigDecimal value) {
        return "Q " + new DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(Locale.US))
                .format(value == null ? BigDecimal.ZERO : value.setScale(0, RoundingMode.HALF_UP));
    }

    private static String oneDecimal(double value) {
        return BigDecimal.valueOf(value).setScale(1, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }
}
