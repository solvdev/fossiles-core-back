package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Avisos por WhatsApp al cliente de la tienda en línea: «recibimos tu pedido» al entrar el pedido (o, si está encendido,
 * el mensaje que de una vez le pide el número de autorización o que confirme su dirección) y «va en camino» al
 * asignarle guía. Son plantillas aprobadas en Meta (el cliente no ha escrito antes) y salen por la cola normal, con el
 * modo de envío de WhatsApp (OFF / TEST / LIVE). Cada aviso se enciende con su ajuste; apagados no hacen nada.
 * Un fallo aquí nunca detiene el pedido.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WaStoreOrderNotifier {

    public static final String P_ORDER = "PEDIDO_WEB";
    public static final String P_GUIDE = "GUIA_WEB";
    public static final String P_CONFIRMED = "CONFIRMADO_WEB";
    public static final String P_CANCELLED = "CANCELADO_WEB";
    public static final String P_UNPAID = "SIN_TERMINAR_WEB";
    public static final String P_INVOICE = "FACTURA_LINEA";
    /** Dónde se ve una factura FEL certificada; el identificador va al final (botón de la plantilla). */
    static final String INVOICE_URL = "https://report.feel.com.gt/ingfacereport/ingfacereport_documento?uuid=";
    static final String INVOICE_TEXT = "¡Hola {{1}}! 🧾 Aquí está la factura electrónica de tu compra en *Fossiles*.\n\n"
            + "🧾 *Factura:* {{2}}\n💰 *Total:* {{3}}\n\n"
            + "👉 Toca el botón para verla, descargarla o imprimirla.\n\n¡Gracias por tu compra! 🤎";
    static final String SOURCE_UNPAID = "STORE_ABANDONED";
    static final String SOURCE_ORDER = "STORE_ORDER";
    static final String SOURCE_SALE = "ONLINE_SALE";
    /** Solo se avisa de guías de envíos recientes: al encender el aviso no se escribe a pedidos viejos. */
    static final int GUIDE_DAYS = 3;

    private final JdbcTemplate jdbc;
    private final WaStore store;
    private final WaSettingsService settings;
    private final ObjectMapper mapper;

    // ─── Pedido recibido ────────────────────────────────────────────

    /** Se llama al entrar un pedido de la página (quede por confirmar o entre directo). */
    public void orderReceived(OrderRequest req) {
        try {
            if (!settings.tablesReady()) {
                return;
            }
            boolean cashOnDelivery = "CONTRA_ENTREGA".equals(req.getPaymentMethod());
            // Encendido, el bot pide de una vez lo que falta para confirmar y ese mensaje sale en lugar del aviso simple.
            boolean ask = settings.getBool(cashOnDelivery ? WaSettingsService.STORE_NOTIFY_ASK_COD : WaSettingsService.STORE_NOTIFY_ASK_CARD);
            if (!ask && !settings.getBool(WaSettingsService.STORE_NOTIFY_ORDER)) {
                return;
            }
            String orderId = req.getStoreOrderId().trim();
            String phone = WaPhone.normalize(req.getPhone());
            if (phone == null || alreadySent(P_ORDER, orderId)) {
                return;
            }
            Long contactId = contact(phone, req.getCustomerName());
            if (contactId == null) {
                return;
            }
            String name = firstName(req.getCustomerName());
            String templateSetting = WaSettingsService.STORE_ORDER_TEMPLATE;
            String textSetting = WaSettingsService.STORE_ORDER_TEMPLATE_TEXT;
            List<String> params = List.of(name, orderId, cashOnDelivery ? "pago contra entrega" : "pago con tarjeta");
            if (ask && cashOnDelivery) {
                templateSetting = WaSettingsService.STORE_ASK_COD_TEMPLATE;
                textSetting = WaSettingsService.STORE_ASK_COD_TEMPLATE_TEXT;
                String address = (req.getAddress() == null ? "" : req.getAddress()) + (req.getDepartment() == null ? "" : ", " + req.getDepartment());
                params = List.of(name, orderId, WaKioskRemarketingService.money(total(req)),
                        oneLine(address.replaceFirst("^, ", ""), "la dirección que escribiste en tu pedido"));
            } else if (ask) {
                templateSetting = WaSettingsService.STORE_ASK_CARD_TEMPLATE;
                textSetting = WaSettingsService.STORE_ASK_CARD_TEMPLATE_TEXT;
                params = List.of(name, orderId, WaKioskRemarketingService.money(total(req)));
            }
            store.enqueue(WaStore.Draft.builder()
                    .contactId(contactId).phone(phone)
                    .channel(WaStore.CH_VENTA_LINEA).purpose(P_ORDER).msgType("TEMPLATE")
                    .templateName(settings.get(templateSetting))
                    .templateLang(settings.get(WaSettingsService.STORE_TEMPLATE_LANG))
                    .templateParams(mapper.writeValueAsString(params))
                    .body(WaStoreTemplateService.render(WaStoreTemplateService.text(settings, textSetting), params))
                    .sourceType(SOURCE_ORDER)
                    .build());
        } catch (Exception e) {
            log.warn("Tienda: no se pudo poner en cola el aviso de pedido recibido: {}", e.getMessage());
        }
    }

    /**
     * Venta en línea le pide al bot que escriba (o vuelva a escribir) al cliente lo que falta para confirmar el pedido:
     * el número de autorización o que confirme su dirección. Lo manda una persona con el botón de la tarjeta, así que
     * los problemas sí se dicen: devuelve por qué no se pudo, o null si quedó en cola.
     */
    public String askNow(OrderRequest req) throws Exception {
        if (!settings.tablesReady() || "OFF".equals(settings.sendMode())) {
            return "El envío de WhatsApp está apagado (Marketing > WhatsApp > Configuración).";
        }
        String orderId = req.getStoreOrderId().trim();
        String phone = WaPhone.normalize(req.getPhone());
        if (phone == null) {
            return "El teléfono del cliente no es un número válido para WhatsApp.";
        }
        Long contactId = contact(phone, req.getCustomerName());
        if (contactId == null) {
            return "Este cliente pidió no recibir mensajes o está bloqueado.";
        }
        Integer queued = jdbc.queryForObject("SELECT COUNT(*) FROM wa_message WHERE purpose = ? AND source_type = ? "
                + "AND status = 'EN_COLA' AND STRPOS(COALESCE(body, ''), ?) > 0", Integer.class, P_ORDER, SOURCE_ORDER, orderId);
        if (queued != null && queued > 0) {
            return "Ya hay un mensaje por salir para este pedido. Espera un momento.";
        }
        boolean cashOnDelivery = "CONTRA_ENTREGA".equals(req.getPaymentMethod());
        String name = firstName(req.getCustomerName());
        String templateSetting = WaSettingsService.STORE_ASK_CARD_TEMPLATE;
        String textSetting = WaSettingsService.STORE_ASK_CARD_TEMPLATE_TEXT;
        List<String> params = List.of(name, orderId, WaKioskRemarketingService.money(total(req)));
        if (cashOnDelivery) {
            templateSetting = WaSettingsService.STORE_ASK_COD_TEMPLATE;
            textSetting = WaSettingsService.STORE_ASK_COD_TEMPLATE_TEXT;
            String address = (req.getAddress() == null ? "" : req.getAddress()) + (req.getDepartment() == null ? "" : ", " + req.getDepartment());
            params = List.of(name, orderId, WaKioskRemarketingService.money(total(req)),
                    oneLine(address.replaceFirst("^, ", ""), "la dirección que escribiste en tu pedido"));
        }
        store.enqueue(WaStore.Draft.builder()
                .contactId(contactId).phone(phone)
                .channel(WaStore.CH_VENTA_LINEA).purpose(P_ORDER).msgType("TEMPLATE")
                .templateName(settings.get(templateSetting))
                .templateLang(settings.get(WaSettingsService.STORE_TEMPLATE_LANG))
                .templateParams(mapper.writeValueAsString(params))
                .body(WaStoreTemplateService.render(WaStoreTemplateService.text(settings, textSetting), params))
                .sourceType(SOURCE_ORDER)
                .build());
        return null;
    }

    /** Productos más envío: lo mismo que ve venta en línea en el pedido por confirmar. */
    static BigDecimal total(OrderRequest req) {
        BigDecimal total = req.getShippingCost() == null ? BigDecimal.ZERO : req.getShippingCost();
        if (req.getItems() != null) {
            for (var item : req.getItems()) {
                if (item.getUnitPrice() != null && item.getQuantity() != null) {
                    total = total.add(item.getUnitPrice().multiply(BigDecimal.valueOf(item.getQuantity())));
                }
            }
        }
        return total;
    }

    // ─── Lo que contestó el cliente ─────────────────────────────────

    /**
     * Para la tarjeta del pedido por confirmar: si ya se le escribió al cliente por WhatsApp, cómo va ese mensaje y qué
     * ha contestado desde entonces. Con tarjeta, busca en sus respuestas el número de autorización y dice si es el del
     * cobro ({@code chargedAuthorization}, que nunca se devuelve). Sin WhatsApp o sin mensaje: mapa vacío.
     */
    public Map<String, Object> customerReply(String orderId, boolean paid, String chargedAuthorization) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            if (!settings.tablesReady()) {
                return out;
            }
            List<Map<String, Object>> sent = jdbc.queryForList("SELECT id, contact_id, status, template_name FROM wa_message "
                    + "WHERE purpose = ? AND source_type = ? AND STRPOS(COALESCE(body, ''), ?) > 0 ORDER BY id DESC LIMIT 10",
                    P_ORDER, SOURCE_ORDER, orderId);
            if (sent.isEmpty() || sent.get(0).get("contact_id") == null) {
                return out;
            }
            // El estado es el del último mensaje; las respuestas cuentan desde el primero (pudo volver a pedirse).
            Map<String, Object> message = sent.get(0);
            Object firstId = sent.get(sent.size() - 1).get("id");
            String template = String.valueOf(message.get("template_name"));
            out.put("waStatus", String.valueOf(message.get("status")));
            out.put("waAsked", template.equals(settings.get(WaSettingsService.STORE_ASK_CARD_TEMPLATE))
                    || template.equals(settings.get(WaSettingsService.STORE_ASK_COD_TEMPLATE)));
            out.put("waContactId", message.get("contact_id"));
            List<String> replies = jdbc.queryForList("SELECT COALESCE(body, '') FROM wa_message WHERE contact_id = ? "
                    + "AND direction = 'IN' AND id > ? ORDER BY id LIMIT 30", String.class,
                    message.get("contact_id"), firstId);
            replies.removeIf(String::isBlank);
            List<String> shown = new ArrayList<>();
            for (String r : replies.subList(Math.max(0, replies.size() - 3), replies.size())) {
                shown.add(r.length() > 300 ? r.substring(0, 300) + "…" : r);
            }
            out.put("waReplies", shown);
            if (paid) {
                String found = findAuthorization(replies, chargedAuthorization, orderId);
                if (found != null) {
                    out.put("waAuthorization", found);
                    out.put("waMatches", !plain(chargedAuthorization).isEmpty() && plain(found).equals(plain(chargedAuthorization)));
                }
            }
        } catch (Exception e) {
            log.warn("Tienda: no se pudo leer la respuesta del cliente del pedido {}: {}", orderId, e.getMessage());
        }
        return out;
    }

    /**
     * El número de autorización que escribió el cliente. Si en alguna respuesta viene el del cobro (aunque lo separe con
     * espacios o guiones) es ese; si no, el último dato con números que mandó (sin contar el número de pedido).
     */
    static String findAuthorization(List<String> replies, String chargedAuthorization, String orderId) {
        String charged = plain(chargedAuthorization);
        String order = plain(orderId);
        String last = null;
        for (String reply : replies) {
            if (charged.length() >= 4 && plain(reply).contains(charged)) {
                return charged;
            }
            for (String token : reply.split("[^A-Za-z0-9]+")) {
                String t = token.toUpperCase();
                if (t.length() >= 4 && t.length() <= 20 && t.matches(".*\\d.*") && !order.contains(t)) {
                    last = t;
                }
            }
        }
        return last;
    }

    private static String plain(String value) {
        return value == null ? "" : value.replaceAll("[^A-Za-z0-9]", "").toUpperCase();
    }

    // ─── Va en camino ───────────────────────────────────────────────

    /** Se llama cuando venta en línea confirma el pedido y ya quedó creada la venta. */
    public void orderConfirmed(OrderRequest req) {
        try {
            if (!settings.tablesReady() || !settings.getBool(WaSettingsService.STORE_NOTIFY_CONFIRMED)) {
                return;
            }
            String orderId = req.getStoreOrderId().trim();
            String phone = WaPhone.normalize(req.getPhone());
            if (phone == null || alreadySent(P_CONFIRMED, orderId)) {
                return;
            }
            Long contactId = contact(phone, req.getCustomerName());
            if (contactId == null) {
                return;
            }
            List<String> params = List.of(firstName(req.getCustomerName()), orderId);
            store.enqueue(WaStore.Draft.builder()
                    .contactId(contactId).phone(phone)
                    .channel(WaStore.CH_VENTA_LINEA).purpose(P_CONFIRMED).msgType("TEMPLATE")
                    .templateName(settings.get(WaSettingsService.STORE_CONFIRMED_TEMPLATE))
                    .templateLang(settings.get(WaSettingsService.STORE_TEMPLATE_LANG))
                    .templateParams(mapper.writeValueAsString(params))
                    .body(WaStoreTemplateService.render(
                            WaStoreTemplateService.text(settings, WaSettingsService.STORE_CONFIRMED_TEMPLATE_TEXT), params))
                    .sourceType(SOURCE_ORDER)
                    .build());
        } catch (Exception e) {
            log.warn("Tienda: no se pudo poner en cola el aviso de pedido confirmado: {}", e.getMessage());
        }
    }

    /**
     * Tareas del bot y de los avisos (WhatsApp, correos de la tienda). Con el bot en su propio proceso, el del ERP
     * arranca con APP_JOBS_BOT=false para que no se manden dos veces. Por defecto encendidas: un solo proceso hace todo.
     */
    @org.springframework.beans.factory.annotation.Value("${app.jobs.bot:true}")
    private boolean botJobs = true;

    @Scheduled(fixedDelay = 5 * 60 * 1000L, initialDelay = 4 * 60 * 1000L)
    public void tick() {
        if (!botJobs) {
            return;
        }
        try {
            if (!settings.tablesReady() || "OFF".equals(settings.sendMode())) {
                return;
            }
            if (settings.getBool(WaSettingsService.STORE_NOTIFY_GUIDE)) {
                int queued = enqueueGuides();
                if (queued > 0) {
                    log.info("Tienda: {} avisos de guía en cola", queued);
                }
            }
            if (settings.getBool(WaSettingsService.STORE_NOTIFY_CANCELLED)) {
                enqueueCancelled();
            }
            if (settings.getBool(WaSettingsService.STORE_NOTIFY_INVOICE)) {
                int queued = enqueueInvoices();
                if (queued > 0) {
                    log.info("Venta en línea: {} facturas en cola para WhatsApp", queued);
                }
            }
        } catch (Exception e) {
            log.warn("Tienda: no se pudieron programar los avisos de la tienda: {}", e.getMessage());
        }
    }

    // ─── Pedido cancelado ───────────────────────────────────────────

    /** Se llama cuando venta en línea descarta un pedido que estaba por confirmar. */
    public void orderCancelled(OrderRequest req) {
        try {
            if (!settings.tablesReady() || !settings.getBool(WaSettingsService.STORE_NOTIFY_CANCELLED)) {
                return;
            }
            String orderId = req.getStoreOrderId().trim();
            String phone = WaPhone.normalize(req.getPhone());
            if (phone == null || alreadyCancelled(orderId)) {
                return;
            }
            cancelled(phone, req.getCustomerName(), orderId, SOURCE_ORDER, null);
        } catch (Exception e) {
            log.warn("Tienda: no se pudo poner en cola el aviso de pedido cancelado: {}", e.getMessage());
        }
    }

    /** Pedidos de la página cuya venta quedó cancelada o anulada en estos días y aún no tienen el aviso. */
    public int enqueueCancelled() throws Exception {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.id, o.store_order_id, s.customer_name, s.phone "
                        + "FROM store_order o JOIN online_sale s ON s.id = o.online_sale_id "
                        + "WHERE s.status IN ('CANCELADO', 'ANULADA') AND s.updated_at >= ? ORDER BY s.id LIMIT 50",
                Timestamp.valueOf(LocalDateTime.now().minusDays(GUIDE_DAYS)));
        int queued = 0;
        for (Map<String, Object> row : rows) {
            String orderId = String.valueOf(row.get("store_order_id"));
            String phone = WaPhone.normalize((String) row.get("phone"));
            if (phone == null || alreadyCancelled(orderId)) {
                continue;
            }
            if (cancelled(phone, (String) row.get("customer_name"), orderId, SOURCE_SALE, ((Number) row.get("id")).longValue())) {
                queued++;
            }
        }
        return queued;
    }

    private boolean cancelled(String phone, String customerName, String orderId, String sourceType, Long sourceId) throws Exception {
        Long contactId = contact(phone, customerName);
        if (contactId == null) {
            return false;
        }
        List<String> params = List.of(firstName(customerName), orderId);
        store.enqueue(WaStore.Draft.builder()
                .contactId(contactId).phone(phone)
                .channel(WaStore.CH_VENTA_LINEA).purpose(P_CANCELLED).msgType("TEMPLATE")
                .templateName(settings.get(WaSettingsService.STORE_CANCELLED_TEMPLATE))
                .templateLang(settings.get(WaSettingsService.STORE_TEMPLATE_LANG))
                .templateParams(mapper.writeValueAsString(params))
                .body(WaStoreTemplateService.render(
                        WaStoreTemplateService.text(settings, WaSettingsService.STORE_CANCELLED_TEMPLATE_TEXT), params))
                .sourceType(sourceType).sourceId(sourceId)
                .build());
        return true;
    }

    /** El aviso de cancelado sale una sola vez por pedido, venga del descarte o de la venta anulada. */
    private boolean alreadyCancelled(String orderId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM wa_message WHERE purpose = ? AND STRPOS(COALESCE(body, ''), ?) > 0",
                Integer.class, P_CANCELLED, orderId);
        return n != null && n > 0;
    }

    /** Pedidos de la página recientes (despachados o creados hace poco), con guía y sin aviso todavía. Devuelve cuántos puso en cola. */
    public int enqueueGuides() throws Exception {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.id, o.store_order_id, s.customer_name, s.phone, s.guide_number, s.shipping_carrier "
                        + "FROM store_order o JOIN online_sale s ON s.id = o.online_sale_id "
                        + "WHERE s.guide_number IS NOT NULL AND TRIM(s.guide_number) <> '' AND COALESCE(s.dispatched_at, o.created_at) >= ? "
                        + "AND NOT EXISTS (SELECT 1 FROM wa_message m WHERE m.source_type = ? AND m.source_id = s.id AND m.purpose = ?) "
                        + "ORDER BY s.id LIMIT 50",
                Timestamp.valueOf(LocalDateTime.now().minusDays(GUIDE_DAYS)), SOURCE_SALE, P_GUIDE);
        int queued = 0;
        for (Map<String, Object> row : rows) {
            String phone = WaPhone.normalize((String) row.get("phone"));
            Long contactId = phone == null ? null : contact(phone, (String) row.get("customer_name"));
            if (contactId == null) {
                continue;
            }
            String name = firstName((String) row.get("customer_name"));
            String orderId = String.valueOf(row.get("store_order_id"));
            String carrier = row.get("shipping_carrier") == null || row.get("shipping_carrier").toString().isBlank()
                    ? "nuestro servicio de mensajería" : row.get("shipping_carrier").toString().trim();
            String guide = row.get("guide_number").toString().trim();
            store.enqueue(WaStore.Draft.builder()
                    .contactId(contactId).phone(phone)
                    .channel(WaStore.CH_VENTA_LINEA).purpose(P_GUIDE).msgType("TEMPLATE")
                    .templateName(settings.get(WaSettingsService.STORE_GUIDE_TEMPLATE))
                    .templateLang(settings.get(WaSettingsService.STORE_TEMPLATE_LANG))
                    .templateParams(mapper.writeValueAsString(List.of(name, orderId, com.fossiles.fossilescorebackend.application.service.store.StoreEmailService.carrierName(carrier), guide)))
                    .body(WaStoreTemplateService.render(
                            WaStoreTemplateService.text(settings, WaSettingsService.STORE_GUIDE_TEMPLATE_TEXT),
                            List.of(name, orderId, com.fossiles.fossilescorebackend.application.service.store.StoreEmailService.carrierName(carrier), guide)))
                    .sourceType(SOURCE_SALE).sourceId(((Number) row.get("id")).longValue())
                    .build());
            queued++;
        }
        return queued;
    }

    // ─── Factura electrónica ────────────────────────────────────────

    /**
     * Ventas en línea (de cualquier origen) a las que se les acaba de certificar la factura FEL y todavía no se les
     * mandó por WhatsApp. Va como plantilla con botón «Ver factura»; si Meta no la tiene aprobada y el cliente escribió
     * hace menos de 24 h, sale como mensaje normal con el mismo botón. Devuelve cuántas puso en cola.
     */
    public int enqueueInvoices() throws Exception {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.id, s.customer_name, s.phone, i.fel_uuid, i.fel_serie, i.fel_numero, i.total_amount "
                        + "FROM online_sale s JOIN tax_invoice i ON i.id = s.invoice_id "
                        + "WHERE i.fel_uuid IS NOT NULL AND TRIM(i.fel_uuid) <> '' AND i.fel_void_uuid IS NULL "
                        + "AND i.status <> 'VOID' AND i.fel_certified_at >= ? "
                        + "AND NOT EXISTS (SELECT 1 FROM wa_message m WHERE m.source_type = ? AND m.source_id = s.id AND m.purpose = ?) "
                        + "ORDER BY s.id LIMIT 50",
                Timestamp.valueOf(LocalDateTime.now().minusDays(GUIDE_DAYS)), SOURCE_SALE, P_INVOICE);
        int queued = 0;
        for (Map<String, Object> row : rows) {
            String phone = WaPhone.normalize((String) row.get("phone"));
            Long contactId = phone == null ? null : contact(phone, (String) row.get("customer_name"));
            if (contactId == null) {
                continue;
            }
            String uuid = row.get("fel_uuid").toString().trim();
            String serie = row.get("fel_serie") == null ? "" : row.get("fel_serie").toString().trim();
            String numero = row.get("fel_numero") == null ? "" : row.get("fel_numero").toString().trim();
            String number = serie.isEmpty() ? numero : numero.isEmpty() ? serie : serie + "-" + numero;
            List<String> body = List.of(firstName((String) row.get("customer_name")), number.isEmpty() ? uuid : number,
                    row.get("total_amount") instanceof BigDecimal total ? WaKioskRemarketingService.money(total) : "");
            List<String> params = new ArrayList<>(body);
            params.add(WhatsAppCloudClient.BUTTON_PREFIX + INVOICE_URL
                    + java.net.URLEncoder.encode(uuid, java.nio.charset.StandardCharsets.UTF_8));
            store.enqueue(WaStore.Draft.builder()
                    .contactId(contactId).phone(phone)
                    .channel(WaStore.CH_VENTA_LINEA).purpose(P_INVOICE).msgType("TEMPLATE")
                    .templateName(settings.get(WaSettingsService.STORE_INVOICE_TEMPLATE))
                    .templateLang(settings.get(WaSettingsService.STORE_TEMPLATE_LANG))
                    .templateParams(mapper.writeValueAsString(params))
                    .body(WaStoreTemplateService.render(INVOICE_TEXT, body))
                    .sourceType(SOURCE_SALE).sourceId(((Number) row.get("id")).longValue())
                    .build());
            queued++;
        }
        return queued;
    }

    // ─── Pedido sin terminar ────────────────────────────────────────

    /**
     * Recordatorio a quien llegó al pago y no terminó. Lo manda una persona desde «Sin terminar» (no sale solo), así que
     * aquí los problemas sí se dicen: devuelve por qué no se pudo, o null si quedó en cola.
     */
    public String unpaidReminder(long abandonedId, String customerName, String rawPhone, String products, String url) throws Exception {
        if (!settings.tablesReady() || "OFF".equals(settings.sendMode())) {
            return "El envío de WhatsApp está apagado (Marketing > WhatsApp > Configuración).";
        }
        String phone = WaPhone.normalize(rawPhone);
        if (phone == null) {
            return "El teléfono del cliente no es un número válido para WhatsApp.";
        }
        Long contactId = contact(phone, customerName);
        if (contactId == null) {
            return "Este cliente pidió no recibir mensajes o está bloqueado.";
        }
        List<String> params = List.of(firstName(customerName), oneLine(products, "tu pedido"), oneLine(url, "https://fossilescorp.com"));
        store.enqueue(WaStore.Draft.builder()
                .contactId(contactId).phone(phone)
                .channel(WaStore.CH_VENTA_LINEA).purpose(P_UNPAID).msgType("TEMPLATE")
                .templateName(settings.get(WaSettingsService.STORE_UNPAID_TEMPLATE))
                .templateLang(settings.get(WaSettingsService.STORE_TEMPLATE_LANG))
                .templateParams(mapper.writeValueAsString(params))
                .body(WaStoreTemplateService.render(
                        WaStoreTemplateService.text(settings, WaSettingsService.STORE_UNPAID_TEMPLATE_TEXT), params))
                .sourceType(SOURCE_UNPAID).sourceId(abandonedId)
                .build());
        return null;
    }

    /** Meta no acepta saltos de línea, tabulaciones ni muchos espacios dentro de una variable. */
    static String oneLine(String value, String fallback) {
        String v = value == null ? "" : value.replaceAll("\\s+", " ").trim();
        return v.isEmpty() ? fallback : v;
    }

    // ─── Apoyo ──────────────────────────────────────────────────────

    /** Contacto del cliente; null si pidió no recibir mensajes o está bloqueado. */
    private Long contact(String phone, String name) {
        long id = store.upsertContact(phone, name, List.of("VENTA_LINEA"), null, null);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT opt_out_at, blocked_at FROM wa_contact WHERE id = ?", id);
        if (!rows.isEmpty() && (rows.get(0).get("opt_out_at") != null || rows.get(0).get("blocked_at") != null)) {
            return null;
        }
        return id;
    }

    private boolean alreadySent(String purpose, String orderId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM wa_message WHERE purpose = ? AND source_type = ? "
                + "AND STRPOS(COALESCE(body, ''), ?) > 0", Integer.class, purpose, SOURCE_ORDER, orderId);
        return n != null && n > 0;
    }

    /** «maría josé pérez» → «María». Sin nombre: «cliente». */
    static String firstName(String name) {
        String first = name == null ? "" : name.trim().split("\\s+")[0];
        if (first.isEmpty()) {
            return "cliente";
        }
        return first.substring(0, 1).toUpperCase() + first.substring(1).toLowerCase();
    }
}
