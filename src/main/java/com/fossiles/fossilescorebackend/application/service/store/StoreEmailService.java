package com.fossiles.fossilescorebackend.application.service.store;

import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderItem;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderRequest;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.EmailService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaSettingsService;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.util.HtmlUtils;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Correos al cliente de la tienda en línea: «recibimos tu pedido» al entrar el pedido y «va en camino» al asignarle
 * guía. Salen por el buzón propio de la tienda (ajustes STORE_SMTP_*) y cada uno queda en store_email_log con su
 * resultado, para llevar el control y poder reenviarlo. Se guardan EN_COLA y los manda una tarea aparte, así el
 * pedido no espera al servidor de correo. Sin la tabla (script 19) o con el aviso apagado no hace nada.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StoreEmailService {

    public static final String K_ORDER = "PEDIDO";
    public static final String K_GUIDE = "GUIA";
    static final String QUEUED = "EN_COLA";
    static final String SENDING = "ENVIANDO";
    static final String SENT = "ENVIADO";
    static final String FAILED = "FALLO";
    static final int GUIDE_DAYS = 3;

    private final JdbcTemplate jdbc;
    private final WaSettingsService settings;
    private final EmailService email;

    // ─── Pedido recibido ────────────────────────────────────────────

    /** Se llama al entrar un pedido de la página. Un fallo aquí nunca detiene el pedido. */
    public void orderReceived(OrderRequest req) {
        try {
            String to = clean(req.getEmail());
            if (to == null || !tableReady() || !settings.getBool(WaSettingsService.STORE_EMAIL_ORDER)) {
                return;
            }
            String orderId = req.getStoreOrderId().trim();
            if (exists(K_ORDER, "store_order_id", orderId)) {
                return;
            }
            enqueue(K_ORDER, orderId, null, to, "Recibimos tu pedido " + orderId + " · Fossiles", orderBody(req, orderId), null);
        } catch (Exception e) {
            log.warn("Tienda: no se pudo poner en cola el correo de pedido recibido: {}", e.getMessage());
        }
    }

    private String orderBody(OrderRequest req, String orderId) {
        boolean cod = StoreOrderService.isCashOnDelivery(req);
        Map<Long, String> products = names("product", req.getItems().stream().map(OrderItem::getProductId).toList());
        Map<Long, String> colors = names("colors", req.getItems().stream().map(OrderItem::getColorId).toList());
        StringBuilder rows = new StringBuilder();
        BigDecimal total = req.getShippingCost() == null ? BigDecimal.ZERO : req.getShippingCost();
        for (OrderItem item : req.getItems()) {
            BigDecimal line = item.getUnitPrice() == null || item.getQuantity() == null ? null
                    : item.getUnitPrice().multiply(BigDecimal.valueOf(item.getQuantity()));
            if (line != null) {
                total = total.add(line);
            }
            String detail = join(item.getColorId() == null ? null : colors.get(item.getColorId()),
                    item.getSize() == null || item.getSize().isBlank() ? null : "Talla " + item.getSize());
            rows.append("<tr><td style=\"padding:6px 0\">").append(item.getQuantity()).append(" × ")
                    .append(esc(products.getOrDefault(item.getProductId(), "Producto")))
                    .append(detail.isEmpty() ? "" : " <span style=\"color:#78716c\">(" + esc(detail) + ")</span>")
                    .append("</td><td style=\"padding:6px 0;text-align:right;white-space:nowrap\">")
                    .append(line == null ? "" : money(line)).append("</td></tr>");
        }
        if (req.getShippingCost() != null) {
            rows.append("<tr><td style=\"padding:6px 0\">Envío</td><td style=\"padding:6px 0;text-align:right\">")
                    .append(money(req.getShippingCost())).append("</td></tr>");
        }
        rows.append("<tr><td style=\"padding:8px 0;border-top:1px solid #e7e5e4\"><strong>Total</strong></td>"
                + "<td style=\"padding:8px 0;border-top:1px solid #e7e5e4;text-align:right\"><strong>")
                .append(money(total)).append("</strong></td></tr>");
        return layout("Recibimos tu pedido",
                "<p>Hola " + esc(firstName(req.getCustomerName())) + ", gracias por tu compra.</p>"
                        + "<p>Tu número de pedido es <strong style=\"font-family:monospace\">" + esc(orderId) + "</strong> ("
                        + (cod ? "pago contra entrega" : "pago con tarjeta") + ").</p>"
                        + "<table style=\"width:100%;border-collapse:collapse\">" + rows + "</table>"
                        + (req.getAddress() == null || req.getAddress().isBlank() ? ""
                        : "<p><strong>Entrega:</strong> " + esc(req.getAddress()) + "</p>")
                        + "<p>Te contactaremos al teléfono que escribiste para confirmar tu pedido"
                        + (cod ? "." : " y te pediremos el número de autorización de tu pago.") + "</p>");
    }

    // ─── Va en camino ───────────────────────────────────────────────

    @Scheduled(fixedDelay = 60 * 1000L, initialDelay = 5 * 60 * 1000L)
    public void tick() {
        try {
            if (!tableReady()) {
                return;
            }
            if (settings.getBool(WaSettingsService.STORE_EMAIL_GUIDE)) {
                enqueueGuides();
            }
            sendQueued();
        } catch (Exception e) {
            log.warn("Tienda: error en la cola de correos: {}", e.getMessage());
        }
    }

    /** Pedidos de la página recientes, con guía, con correo y sin aviso todavía. Devuelve cuántos puso en cola. */
    public int enqueueGuides() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.id, o.store_order_id, s.customer_name, s.email, s.guide_number, s.shipping_carrier "
                        + "FROM store_order o JOIN online_sale s ON s.id = o.online_sale_id "
                        + "WHERE s.guide_number IS NOT NULL AND TRIM(s.guide_number) <> '' "
                        + "AND s.email IS NOT NULL AND TRIM(s.email) <> '' AND COALESCE(s.dispatched_at, o.created_at) >= ? "
                        + "AND NOT EXISTS (SELECT 1 FROM store_email_log l WHERE l.kind = ? AND l.online_sale_id = s.id) "
                        + "ORDER BY s.id LIMIT 50",
                Timestamp.valueOf(GuatemalaDateTime.now().minusDays(GUIDE_DAYS)), K_GUIDE);
        int queued = 0;
        for (Map<String, Object> raw : rows) {
            Map<String, Object> row = lower(raw);
            String to = clean((String) row.get("email"));
            long saleId = ((Number) row.get("id")).longValue();
            String orderId = String.valueOf(row.get("store_order_id"));
            String guide = row.get("guide_number").toString().trim();
            String carrier = row.get("shipping_carrier") == null || row.get("shipping_carrier").toString().isBlank()
                    ? "nuestro servicio de mensajería" : row.get("shipping_carrier").toString().trim();
            if (to == null) {
                continue;
            }
            enqueue(K_GUIDE, orderId, saleId, to, "Tu pedido " + orderId + " va en camino · Fossiles",
                    layout("Tu pedido va en camino",
                            "<p>Hola " + esc(firstName((String) row.get("customer_name"))) + ", tu pedido <strong style=\"font-family:monospace\">"
                                    + esc(orderId) + "</strong> ya salió con " + esc(carrier) + ".</p>"
                                    + "<p>Número de guía: <strong style=\"font-family:monospace\">" + esc(guide) + "</strong></p>"),
                    null);
            queued++;
        }
        return queued;
    }

    // ─── Cola y registro ────────────────────────────────────────────

    /** Manda lo que está en cola. Devuelve cuántos tomó. */
    public int sendQueued() {
        List<Map<String, Object>> due = jdbc.queryForList(
                "SELECT id, to_email, subject, body FROM store_email_log WHERE status = ? ORDER BY id LIMIT 10", QUEUED);
        for (Map<String, Object> raw : due) {
            Map<String, Object> row = lower(raw);
            long id = ((Number) row.get("id")).longValue();
            // Solo lo manda quien logra tomarlo: evita el doble envío con dos instancias.
            if (jdbc.update("UPDATE store_email_log SET status = ?, attempts = attempts + 1 WHERE id = ? AND status = ?",
                    SENDING, id, QUEUED) != 1) {
                continue;
            }
            try {
                send((String) row.get("to_email"), (String) row.get("subject"), (String) row.get("body"));
                jdbc.update("UPDATE store_email_log SET status = ?, error = NULL, sent_at = ? WHERE id = ?",
                        SENT, Timestamp.valueOf(GuatemalaDateTime.now()), id);
            } catch (Exception e) {
                String reason = e.getMessage() == null ? "Error al enviar" : e.getMessage();
                jdbc.update("UPDATE store_email_log SET status = ?, error = ? WHERE id = ?",
                        FAILED, reason.length() > 500 ? reason.substring(0, 500) : reason, id);
            }
        }
        return due.size();
    }

    /** Sale por el buzón propio de la tienda (Ajustes), no por el correo de avisos internos de Core. */
    private void send(String to, String subject, String body) {
        String host = settings.get(WaSettingsService.STORE_SMTP_HOST).trim();
        String user = settings.get(WaSettingsService.STORE_SMTP_USER).trim();
        String password = settings.get(WaSettingsService.STORE_SMTP_PASSWORD);
        if (host.isEmpty() || user.isEmpty() || password == null || password.isBlank()) {
            throw new IllegalStateException("Falta configurar el buzón de salida de la tienda (Ajustes y descuentos).");
        }
        email.sendWith(host, settings.getInt(WaSettingsService.STORE_SMTP_PORT, 465), user, password,
                settings.get(WaSettingsService.STORE_SMTP_FROM_NAME), to, subject, body);
    }

    /** Últimos correos, del más reciente al más viejo. {@code q} busca en pedido o destinatario. */
    public List<Map<String, Object>> list(String q) {
        if (!tableReady()) {
            return List.of();
        }
        String like = "%" + (q == null ? "" : q.trim().toLowerCase(Locale.ROOT)) + "%";
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> raw : jdbc.queryForList(
                "SELECT id, kind, store_order_id, to_email, subject, status, error, attempts, created_at, sent_at "
                        + "FROM store_email_log WHERE LOWER(COALESCE(store_order_id, '')) LIKE ? OR LOWER(to_email) LIKE ? "
                        + "ORDER BY id DESC LIMIT 200", like, like)) {
            Map<String, Object> row = lower(raw);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", row.get("id"));
            m.put("kind", row.get("kind"));
            m.put("storeOrderId", row.get("store_order_id"));
            m.put("to", row.get("to_email"));
            m.put("subject", row.get("subject"));
            m.put("status", row.get("status"));
            m.put("error", row.get("error"));
            m.put("attempts", row.get("attempts"));
            m.put("createdAt", row.get("created_at") == null ? null : row.get("created_at").toString());
            m.put("sentAt", row.get("sent_at") == null ? null : row.get("sent_at").toString());
            out.add(m);
        }
        return out;
    }

    /** El cuerpo del correo tal como se envió, para verlo en pantalla. */
    public Map<String, Object> body(long id) throws BusinessException {
        Map<String, Object> row = one(id);
        return Map.of("subject", row.get("subject"), "to", row.get("to_email"), "html", row.get("body"));
    }

    /** Vuelve a poner el mismo correo en cola (queda como una fila nueva en el registro). */
    public void resend(long id, Long userId) throws BusinessException {
        Map<String, Object> row = one(id);
        enqueue((String) row.get("kind"), (String) row.get("store_order_id"),
                row.get("online_sale_id") == null ? null : ((Number) row.get("online_sale_id")).longValue(),
                (String) row.get("to_email"), (String) row.get("subject"), (String) row.get("body"), userId);
    }

    private Map<String, Object> one(long id) throws BusinessException {
        if (!tableReady()) {
            throw new BusinessException("Falta correr el script 19 (registro de correos de la tienda).");
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM store_email_log WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException("Ese correo ya no existe.");
        }
        return lower(rows.get(0));
    }

    private void enqueue(String kind, String orderId, Long saleId, String to, String subject, String body, Long userId) {
        jdbc.update("INSERT INTO store_email_log (kind, store_order_id, online_sale_id, to_email, subject, body, status, "
                        + "attempts, created_at, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?)",
                kind, orderId, saleId, to, subject.length() > 200 ? subject.substring(0, 200) : subject, body, QUEUED,
                Timestamp.valueOf(GuatemalaDateTime.now()), userId);
    }

    private boolean exists(String kind, String column, Object value) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM store_email_log WHERE kind = ? AND " + column + " = ?",
                Integer.class, kind, value);
        return n != null && n > 0;
    }

    boolean tableReady() {
        try {
            jdbc.queryForObject("SELECT COUNT(*) FROM store_email_log WHERE 1 = 0", Integer.class);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ─── Apoyo ──────────────────────────────────────────────────────

    private Map<Long, String> names(String table, List<Long> ids) {
        Map<Long, String> out = new HashMap<>();
        for (Long id : ids) {
            if (id != null && !out.containsKey(id)) {
                List<String> found = jdbc.queryForList("SELECT name FROM " + table + " WHERE id = ?", String.class, id);
                if (!found.isEmpty() && found.get(0) != null) {
                    out.put(id, found.get(0));
                }
            }
        }
        return out;
    }

    private static String layout(String title, String content) {
        return "<div style=\"font-family:Arial,Helvetica,sans-serif;color:#1c1917;max-width:560px;margin:0 auto;padding:24px\">"
                + "<p style=\"font-size:20px;font-weight:bold;letter-spacing:2px;margin:0 0 16px\">FOSSILES</p>"
                + "<h1 style=\"font-size:18px;margin:0 0 12px\">" + esc(title) + "</h1>" + content
                + "<p><a href=\"https://fossilescorp.com/seguimiento\" style=\"color:#1c1917\">Sigue tu pedido aquí</a></p>"
                + "<p style=\"color:#78716c;font-size:12px;margin-top:24px\">Fossiles · fossilescorp.com<br>"
                + "Este correo se envió porque hiciste un pedido en nuestra página.</p></div>";
    }

    /** Correo limpio y con forma válida, o null. */
    static String clean(String raw) {
        String v = raw == null ? "" : raw.trim();
        return v.matches("[^@\\s,;<>]+@[^@\\s,;<>]+\\.[^@\\s,;<>]+") && v.length() <= 200 ? v : null;
    }

    static String firstName(String name) {
        String first = name == null ? "" : name.trim().split("\\s+")[0];
        return first.isEmpty() ? "cliente" : first.substring(0, 1).toUpperCase() + first.substring(1).toLowerCase();
    }

    private static String join(String a, String b) {
        return a == null ? (b == null ? "" : b) : (b == null ? a : a + ", " + b);
    }

    private static String money(BigDecimal v) {
        return "Q" + v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    private static String esc(String v) {
        return HtmlUtils.htmlEscape(v == null ? "" : v, "UTF-8");
    }

    private static Map<String, Object> lower(Map<String, Object> row) {
        Map<String, Object> out = new HashMap<>();
        row.forEach((k, v) -> out.put(k.toLowerCase(Locale.ROOT), v));
        return out;
    }
}
