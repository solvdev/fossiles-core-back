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
    public static final String K_INVOICE = "FACTURA";
    public static final String K_CONFIRMED = "CONFIRMADO";
    public static final String K_CANCELLED = "CANCELADO";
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
            enqueue(K_ORDER, orderId, null, to, "Recibimos tu pedido " + orderId + " · Fossiles", orderBody(req, orderId, false), null);
        } catch (Exception e) {
            log.warn("Tienda: no se pudo poner en cola el correo de pedido recibido: {}", e.getMessage());
        }
    }

    /** Se llama cuando venta en línea confirma el pedido y ya quedó creada la venta. */
    public void orderConfirmed(OrderRequest req) {
        try {
            String to = clean(req.getEmail());
            if (to == null || !tableReady() || !settings.getBool(WaSettingsService.STORE_EMAIL_CONFIRMED)) {
                return;
            }
            String orderId = req.getStoreOrderId().trim();
            if (exists(K_CONFIRMED, "store_order_id", orderId)) {
                return;
            }
            enqueue(K_CONFIRMED, orderId, null, to, "Tu pedido " + orderId + " está confirmado · Fossiles",
                    orderBody(req, orderId, true), null);
        } catch (Exception e) {
            log.warn("Tienda: no se pudo poner en cola el correo de pedido confirmado: {}", e.getMessage());
        }
    }

    private String orderBody(OrderRequest req, String orderId, boolean confirmed) {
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
            String color = item.getColorId() == null ? null : colors.get(item.getColorId());
            String detail = join(color == null ? null : title(color),
                    item.getSize() == null || item.getSize().isBlank() ? null : "Talla " + item.getSize());
            String photo = photo(item.getProductId(), color);
            rows.append("<tr>")
                    .append("<td width=\"76\" style=\"padding:12px 0;border-bottom:1px solid #e7e2da;vertical-align:top\">")
                    .append(photo == null
                            ? "<div style=\"width:64px;height:64px;background:#f3efe9;border-radius:6px\"></div>"
                            : "<img src=\"" + esc(photo) + "\" width=\"64\" height=\"64\" alt=\"\" style=\"display:block;width:64px;"
                            + "height:64px;object-fit:cover;border-radius:6px;border:1px solid #e7e2da\">")
                    .append("</td><td style=\"padding:12px 0;border-bottom:1px solid #e7e2da;vertical-align:top\">")
                    .append("<div style=\"font-weight:bold;color:#1c1917\">").append(esc(title(products.getOrDefault(item.getProductId(), "Producto"))))
                    .append("</div>")
                    .append(detail.isEmpty() ? "" : "<div style=\"color:#78716c;font-size:13px\">" + esc(detail) + "</div>")
                    .append("<div style=\"color:#78716c;font-size:13px\">Cantidad: ").append(item.getQuantity()).append("</div>")
                    .append("</td><td style=\"padding:12px 0;border-bottom:1px solid #e7e2da;vertical-align:top;text-align:right;"
                            + "white-space:nowrap;color:#1c1917\">")
                    .append(line == null ? "" : money(line)).append("</td></tr>");
        }
        String totals = (req.getShippingCost() == null ? "" : "<tr><td style=\"padding:10px 0 2px;color:#78716c\">Envío</td>"
                + "<td style=\"padding:10px 0 2px;text-align:right;color:#44403c\">" + money(req.getShippingCost()) + "</td></tr>")
                + "<tr><td style=\"padding:6px 0;font-size:17px;font-weight:bold;color:#1c1917\">Total</td>"
                + "<td style=\"padding:6px 0;text-align:right;font-size:17px;font-weight:bold;color:#1c1917\">" + money(total) + "</td></tr>";
        String nit = req.getNit() == null ? "" : req.getNit().trim();
        boolean invoice = !nit.isEmpty() && !"CF".equalsIgnoreCase(nit.replace("/", ""));
        String next = !confirmed
                ? "Te contactaremos al teléfono que escribiste para confirmar tu pedido"
                + (cod ? "." : " y te pediremos el número de autorización de tu pago.")
                : "Ya lo estamos preparando. Te avisaremos cuando vaya en camino, con el número de guía."
                + (cod ? " Si necesitas factura, puedes solicitarla por WhatsApp después de recibir y pagar tu pedido."
                : invoice ? " La factura electrónica a tu NIT te llegará a este mismo correo."
                : " Tu factura electrónica te llegará a este mismo correo.");
        return layout(confirmed ? "Tu pedido está confirmado" : "Recibimos tu pedido",
                "<p style=\"margin:0 0 18px\">Hola " + esc(firstName(req.getCustomerName()))
                        + (confirmed ? ", confirmamos tu pedido. " : ", gracias por tu compra. ")
                        + "Este es el resumen de tu pedido.</p>"
                        + box("Número de pedido", orderId, cod ? "Pago contra entrega" : "Pago con tarjeta")
                        + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"border-collapse:collapse;"
                        + "margin-top:8px\">" + rows + "</table>"
                        + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"border-collapse:collapse\">"
                        + totals + "</table>"
                        + (req.getAddress() == null || req.getAddress().isBlank() ? ""
                        : section("Entrega", esc(req.getAddress())))
                        + section("Qué sigue", next));
    }

    // ─── Va en camino ───────────────────────────────────────────────

    /**
     * Tareas del bot y de los avisos (WhatsApp, correos de la tienda). Con el bot en su propio proceso, el del ERP
     * arranca con APP_JOBS_BOT=false para que no se manden dos veces. Por defecto encendidas: un solo proceso hace todo.
     */
    @org.springframework.beans.factory.annotation.Value("${app.jobs.bot:true}")
    private boolean botJobs = true;

    @Scheduled(fixedDelay = 60 * 1000L, initialDelay = 5 * 60 * 1000L)
    public void tick() {
        if (!botJobs) {
            return;
        }
        try {
            if (!tableReady()) {
                return;
            }
            if (settings.getBool(WaSettingsService.STORE_EMAIL_GUIDE)) {
                enqueueGuides();
            }
            if (settings.getBool(WaSettingsService.STORE_EMAIL_INVOICE)) {
                enqueueInvoices();
            }
            if (settings.getBool(WaSettingsService.STORE_EMAIL_CANCELLED)) {
                enqueueCancelled();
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
                            "<p style=\"margin:0 0 18px\">Hola " + esc(firstName((String) row.get("customer_name")))
                                    + ", tu pedido " + esc(orderId) + " ya salió de nuestra bodega.</p>"
                                    + box("Número de guía", guide, "Transporte: " + carrierName(carrier))
                                    + section("Qué sigue", "El transporte te contactará para la entrega. "
                                    + (carrierUrl(carrier) == null ? "Ten a la mano tu número de guía por si te lo piden."
                                    : "Con el botón de abajo abres el rastreo de " + esc(carrierName(carrier))
                                    + ": escribe ahí tu número de guía para ver por dónde va y cuándo fue entregado.")),
                            carrierUrl(carrier) == null ? "Seguir mi pedido" : "Rastrear en " + carrierName(carrier),
                            carrierUrl(carrier) == null ? "https://fossilescorp.com/seguimiento" : carrierUrl(carrier)),
                    null);
            queued++;
        }
        return queued;
    }

    /**
     * Ventas en línea (de la página, del chat o digitadas) cuya factura electrónica ya fue certificada, a su NIT o como
     * consumidor final, de clientes que dejaron correo. Devuelve cuántos puso en cola.
     */
    public int enqueueInvoices() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.id, o.store_order_id, s.sale_number, s.customer_name, s.email, i.fel_uuid, i.fel_serie, i.fel_numero, "
                        + "i.customer_tax_id, i.customer_name AS invoice_name, i.total_amount "
                        + "FROM online_sale s JOIN tax_invoice i ON i.id = s.invoice_id "
                        + "LEFT JOIN store_order o ON o.online_sale_id = s.id "
                        + "WHERE i.fel_uuid IS NOT NULL AND TRIM(i.fel_uuid) <> '' AND i.fel_void_uuid IS NULL "
                        + "AND i.status <> 'VOID' AND i.fel_certified_at >= ? "
                        + "AND s.email IS NOT NULL AND TRIM(s.email) <> '' "
                        + "AND NOT EXISTS (SELECT 1 FROM store_email_log l WHERE l.kind = ? AND l.online_sale_id = s.id) "
                        + "ORDER BY s.id LIMIT 50",
                Timestamp.valueOf(GuatemalaDateTime.now().minusDays(GUIDE_DAYS)), K_INVOICE);
        int queued = 0;
        for (Map<String, Object> raw : rows) {
            Map<String, Object> row = lower(raw);
            String to = clean((String) row.get("email"));
            if (to == null) {
                continue;
            }
            // Venta que no entró por la página: no tiene pedido web, se nombra por su número de venta.
            String storeOrderId = row.get("store_order_id") == null ? null : row.get("store_order_id").toString();
            String orderId = storeOrderId != null ? storeOrderId : "n.º " + str(row.get("sale_number"));
            String uuid = row.get("fel_uuid").toString().trim();
            String number = join2(str(row.get("fel_serie")), str(row.get("fel_numero")));
            String name = str(row.get("invoice_name"));
            String taxId = str(row.get("customer_tax_id")).replace("/", "").toUpperCase(Locale.ROOT);
            boolean finalConsumer = taxId.isEmpty() || "CF".equals(taxId);
            enqueue(K_INVOICE, storeOrderId, ((Number) row.get("id")).longValue(), to, "Tu factura del pedido " + orderId + " · Fossiles",
                    layout("Tu factura electrónica",
                            "<p style=\"margin:0 0 18px\">Hola " + esc(firstName((String) row.get("customer_name")))
                                    + ", esta es la factura electrónica de tu pedido " + esc(orderId) + ".</p>"
                                    + box("Factura", number.isEmpty() ? uuid : number, finalConsumer ? "Consumidor final"
                                    : "NIT " + taxId + (name.isEmpty() ? "" : " · " + name))
                                    + (row.get("total_amount") instanceof BigDecimal total
                                    ? section("Total facturado", "<strong style=\"color:#1c1917\">" + money(total) + "</strong>") : "")
                                    + section("Número de autorización", "<span style=\"font-family:'Courier New',Courier,monospace;"
                                    + "font-size:13px\">" + esc(uuid) + "</span>")
                                    + section("Cómo verla", "Con el botón de abajo abres la factura para verla, descargarla o "
                                    + "imprimirla. Es un documento tributario electrónico autorizado por la SAT."),
                            "Ver mi factura", "https://report.feel.com.gt/ingfacereport/ingfacereport_documento?uuid="
                                    + java.net.URLEncoder.encode(uuid, java.nio.charset.StandardCharsets.UTF_8)),
                    null);
            queued++;
        }
        return queued;
    }

    // ─── Pedido cancelado ───────────────────────────────────────────

    /** Se llama cuando venta en línea descarta un pedido que estaba por confirmar. */
    public void orderCancelled(OrderRequest req, String reason) {
        try {
            String to = clean(req.getEmail());
            if (to == null || !tableReady() || !settings.getBool(WaSettingsService.STORE_EMAIL_CANCELLED)) {
                return;
            }
            String orderId = req.getStoreOrderId().trim();
            if (exists(K_CANCELLED, "store_order_id", orderId)) {
                return;
            }
            enqueue(K_CANCELLED, orderId, null, to, "Tu pedido " + orderId + " fue cancelado · Fossiles",
                    cancelledBody(req.getCustomerName(), orderId, StoreOrderService.isCashOnDelivery(req), reason), null);
        } catch (Exception e) {
            log.warn("Tienda: no se pudo poner en cola el correo de pedido cancelado: {}", e.getMessage());
        }
    }

    /**
     * Pedidos de la página cuya venta fue cancelada o anulada en estos días y que aún no tienen el aviso.
     * Devuelve cuántos puso en cola.
     */
    public int enqueueCancelled() {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.id, o.store_order_id, s.customer_name, s.email, s.payment_method, s.status, s.observations "
                        + "FROM store_order o JOIN online_sale s ON s.id = o.online_sale_id "
                        + "WHERE s.status IN ('CANCELADO', 'ANULADA') AND s.updated_at >= ? "
                        + "AND s.email IS NOT NULL AND TRIM(s.email) <> '' "
                        + "AND NOT EXISTS (SELECT 1 FROM store_email_log l WHERE l.kind = ? AND l.store_order_id = o.store_order_id) "
                        + "ORDER BY s.id LIMIT 50",
                Timestamp.valueOf(GuatemalaDateTime.now().minusDays(GUIDE_DAYS)), K_CANCELLED);
        int queued = 0;
        for (Map<String, Object> raw : rows) {
            Map<String, Object> row = lower(raw);
            String to = clean((String) row.get("email"));
            if (to == null) {
                continue;
            }
            String orderId = String.valueOf(row.get("store_order_id"));
            enqueue(K_CANCELLED, orderId, ((Number) row.get("id")).longValue(), to, "Tu pedido " + orderId + " fue cancelado · Fossiles",
                    cancelledBody((String) row.get("customer_name"), orderId, str(row.get("payment_method")).startsWith("CONTRA_ENTREGA"),
                            "ANULADA".equals(row.get("status")) ? annulReason((String) row.get("observations")) : null),
                    null);
            queued++;
        }
        return queued;
    }

    /**
     * El motivo que se escribió al anular la venta. Core lo guarda al final de las observaciones como
     * «ANULADA: motivo (producto a Bodega PT)»; aquí sale solo el motivo, o null si no se escribió.
     */
    public static String annulReason(String observations) {
        if (observations == null) {
            return null;
        }
        int at = observations.lastIndexOf("ANULADA: ");
        if (at < 0) {
            return null;
        }
        String reason = observations.substring(at + 9);
        int end = reason.indexOf(" | ");
        reason = (end >= 0 ? reason.substring(0, end) : reason).replace(" (producto a Bodega PT)", "").trim();
        return reason.isEmpty() || "Sin razón especificada".equalsIgnoreCase(reason) ? null : reason;
    }

    private static String cancelledBody(String customerName, String orderId, boolean cod, String reason) {
        return layout("Tu pedido fue cancelado",
                "<p style=\"margin:0 0 18px\">Hola " + esc(firstName(customerName)) + ", te avisamos que tu pedido fue cancelado.</p>"
                        + box("Número de pedido", orderId, cod ? "Pago contra entrega" : "Pago con tarjeta")
                        + (reason == null || reason.isBlank() ? "" : section("Motivo", esc(reason.trim())))
                        + (cod ? "" : section("Tu pago", "Si se hizo un cobro a tu tarjeta por este pedido, escríbenos por WhatsApp "
                        + "y te ayudamos con la devolución."))
                        + section("¿Fue un error?", "Si no pediste cancelarlo o quieres hacer tu pedido de nuevo, escríbenos por "
                        + "WhatsApp o vuelve a pedirlo en nuestra página."),
                "Ir a la tienda", "https://fossilescorp.com");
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
                if (reason.toLowerCase(Locale.ROOT).contains("authentication failed") || reason.contains("535")) {
                    reason = "El buzón rechazó el correo o la contraseña. Revisa el «Buzón de salida de la tienda» en Ajustes; "
                            + "algunos proveedores piden una contraseña de aplicación en lugar de la normal.";
                } else if (reason.toLowerCase(Locale.ROOT).contains("connect") || reason.contains("UnknownHost")) {
                    reason = "No se pudo conectar al servidor de salida. Revisa el servidor y el puerto en Ajustes. (" + reason + ")";
                }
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
                (String) row.get("to_email"), (String) row.get("subject"), freshBody(row), userId);
    }

    /**
     * Al reenviar «recibimos tu pedido» o «pedido confirmado» el correo se arma de nuevo con el diseño actual, a partir
     * del pedido guardado en store_pending_order. Si ese pedido ya no está (o es otro tipo de correo), sale el guardado.
     */
    private String freshBody(Map<String, Object> row) {
        String stored = (String) row.get("body");
        String kind = (String) row.get("kind");
        String orderId = (String) row.get("store_order_id");
        if (orderId == null || !(K_ORDER.equals(kind) || K_CONFIRMED.equals(kind))) {
            return stored;
        }
        try {
            List<String> data = jdbc.queryForList("SELECT data FROM store_pending_order WHERE store_order_id = ?", String.class, orderId);
            if (data.isEmpty() || data.get(0) == null) {
                return stored;
            }
            OrderRequest req = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                    .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                    .readValue(data.get(0), OrderRequest.class);
            return req.getItems() == null || req.getItems().isEmpty() ? stored : orderBody(req, orderId, K_CONFIRMED.equals(kind));
        } catch (Exception e) {
            return stored;
        }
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

    /** Marco del correo: tablas y estilos en línea, que es lo que respetan Gmail, Outlook y el correo del teléfono. */
    private static String layout(String title, String content) {
        return layout(title, content, "Seguir mi pedido", "https://fossilescorp.com/seguimiento");
    }

    private static String layout(String title, String content, String button, String buttonUrl) {
        return "<div style=\"margin:0;padding:24px 12px;background:#f3efe9\">"
                + "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"max-width:600px;margin:0 auto;"
                + "background:#ffffff;border-radius:10px;border-top:4px solid #c22a22;font-family:Arial,Helvetica,sans-serif;"
                + "font-size:15px;line-height:1.55;color:#44403c\">"
                + "<tr><td style=\"padding:28px 32px 8px;text-align:center\">"
                + "<img src=\"https://fossilescorp.com/img/marca/logo.png\" width=\"60\" alt=\"Fossiles\" style=\"display:inline-block;"
                + "width:60px;height:auto;border:0\"></td></tr>"
                + "<tr><td style=\"padding:8px 32px 0;text-align:center\"><h1 style=\"margin:0;font-family:Georgia,'Times New Roman',serif;"
                + "font-size:24px;font-weight:normal;color:#1c1917\">" + esc(title) + "</h1></td></tr>"
                + "<tr><td style=\"padding:20px 32px 8px\">" + content + "</td></tr>"
                + "<tr><td style=\"padding:16px 32px 28px;text-align:center\">"
                + "<a href=\"" + esc(buttonUrl) + "\" style=\"display:inline-block;background:#1c1917;color:#ffffff;"
                + "text-decoration:none;padding:12px 28px;border-radius:6px;font-weight:bold\">" + esc(button) + "</a></td></tr>"
                + "<tr><td style=\"padding:18px 32px;border-top:1px solid #e7e2da;text-align:center;color:#78716c;font-size:12px\">"
                + "Fossiles · accesorios en cuero hechos en Guatemala<br>"
                + "<a href=\"https://fossilescorp.com\" style=\"color:#78716c\">fossilescorp.com</a><br>"
                + "Recibes este correo porque hiciste un pedido en nuestra página.</td></tr>"
                + "</table></div>";
    }

    /** Recuadro con el dato principal del correo (número de pedido o de guía). {@code value} y {@code note} sin escapar. */
    private static String box(String label, String value, String note) {
        return "<table role=\"presentation\" width=\"100%\" cellpadding=\"0\" cellspacing=\"0\" style=\"background:#faf8f5;"
                + "border:1px solid #e7e2da;border-radius:8px\"><tr><td style=\"padding:14px 18px\">"
                + "<div style=\"font-size:12px;letter-spacing:1px;text-transform:uppercase;color:#78716c\">" + esc(label) + "</div>"
                + "<div style=\"font-family:'Courier New',Courier,monospace;font-size:19px;font-weight:bold;color:#1c1917\">"
                + esc(value) + "</div>"
                + "<div style=\"font-size:13px;color:#78716c\">" + esc(note) + "</div></td></tr></table>";
    }

    /** Bloque con título pequeño. {@code html} ya viene escapado. */
    private static String section(String label, String html) {
        return "<div style=\"margin-top:18px\"><div style=\"font-size:12px;letter-spacing:1px;text-transform:uppercase;color:#78716c\">"
                + esc(label) + "</div><div style=\"color:#44403c\">" + html + "</div></div>";
    }

    /** Primera foto del producto en ese color; si no hay de ese color, la primera del producto. Null si no tiene. */
    private String photo(Long productId, String color) {
        if (productId == null) {
            return null;
        }
        try {
            List<String> urls = jdbc.queryForList("SELECT image_url FROM wa_product_photo WHERE product_id = ? "
                    + "ORDER BY CASE WHEN LOWER(TRIM(COALESCE(color_name, ''))) = ? THEN 0 ELSE 1 END, sort_order, id LIMIT 1",
                    String.class, productId, color == null ? "" : color.trim().toLowerCase(Locale.ROOT));
            return !urls.isEmpty() && urls.get(0) != null && urls.get(0).startsWith("https://") ? urls.get(0) : null;
        } catch (Exception e) {
            return null; // sin la tabla de fotos el correo sale igual, con un recuadro en su lugar
        }
    }

    /** Página de rastreo del transporte, o null si no tiene (motorista propio u otro). */
    public static String carrierUrl(String carrier) {
        String c = carrier == null ? "" : carrier.trim().toUpperCase(Locale.ROOT);
        if (c.startsWith("FORZA")) {
            return "https://rastreo.forzadelivery.com/";
        }
        return c.startsWith("GUATEX") ? "https://guatex.com/paquete/" : null;
    }

    /** «FORZA_DELIVERY» → «Forza Delivery»: el nombre como lo conoce el cliente. */
    public static String carrierName(String carrier) {
        String c = carrier == null ? "" : carrier.trim().toUpperCase(Locale.ROOT);
        if (c.startsWith("FORZA")) {
            return "Forza Delivery";
        }
        if (c.startsWith("GUATEX")) {
            return "Guatex";
        }
        return c.startsWith("MOTORISTA") ? "motorista de Fossiles" : carrier;
    }

    /** «BILLETERA EDWARD» → «Billetera Edward». */
    static String title(String raw) {
        StringBuilder out = new StringBuilder();
        for (String word : (raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT)).split("\\s+")) {
            if (!word.isEmpty()) {
                out.append(out.length() == 0 ? "" : " ").append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
            }
        }
        return out.toString();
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

    private static String str(Object o) {
        return o == null ? "" : o.toString().trim();
    }

    private static String join2(String a, String b) {
        return a.isEmpty() ? b : (b.isEmpty() ? a : a + "-" + b);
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
