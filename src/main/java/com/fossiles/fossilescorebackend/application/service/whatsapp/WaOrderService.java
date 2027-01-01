package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.dto.request.OnlineSaleRequest;
import com.fossiles.fossilescorebackend.application.dto.response.OnlineSaleResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.OnlineSaleService;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pedidos que toma el bot (wa_order) y su paso a Ventas en línea.
 * - Contra entrega con el modo de envío en LIVE: se crea la venta de una vez (PENDIENTE, como cualquier venta nueva).
 * - Depósito y VisaLink (y todo lo de modo TEST): quedan en BORRADOR. El asesor los ve arriba de Ventas en línea, pone
 *   el número de boleta o de autorización y al confirmar se crea la venta con DEPOSITO_LISTO / VISALINK_PAGADO.
 * Mientras es borrador no existe en online_sale: no entra a producción, al libro, a FEL ni a ningún reporte.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaOrderService {

    static final ZoneId GT = ZoneId.of("America/Guatemala");
    static final Set<String> METHODS = Set.of("CONTRA_ENTREGA", "DEPOSITO", "VISALINK");
    /** Recordatorio de pago de un pedido del bot: propósito y origen del mensaje en wa_message. */
    public static final String P_ASK_PAY = "PIDE_PAGO";
    static final String SOURCE_ORDER = "WA_ORDER";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final WaSettingsService settings;
    private final OnlineSaleService onlineSales;
    private final SecurityUtil securityUtil;
    private final WaStore store;
    private final WaStoreTemplateService templates;
    /** Diferido: el bot ya depende de este servicio para guardar sus pedidos. */
    private final ObjectProvider<WaChatbotService> chatbot;

    /** Resultado de guardar un pedido del bot: id en wa_order y, si se creó, la venta. */
    public record Saved(long orderId, Long saleId, String saleNumber, String error) {
    }

    // ------------------------------------------------------------------ desde el bot

    public Saved saveFromBot(long contactId, String phone, WaBotTools.BotOrder order) {
        boolean live = settings.botOrdersLive(contactId);
        String data;
        try {
            data = JSON.writeValueAsString(order);
        } catch (Exception ex) {
            data = "{}";
        }
        String payload = data;
        KeyHolder key = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO wa_order (contact_id, phone, status, payment_method, "
                    + "customer_name, data, total, test_mode) VALUES (?, ?, 'BORRADOR', ?, ?, ?, ?, ?)", Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, contactId);
            ps.setString(2, phone);
            ps.setString(3, order.paymentMethod());
            ps.setString(4, cut(order.customerName(), 160));
            ps.setString(5, payload);
            ps.setBigDecimal(6, order.total());
            ps.setBoolean(7, !live);
            return ps;
        }, key);
        long id = ((Number) key.getKeys().get("id")).longValue();
        // Ningún pedido del bot se vuelve venta solo: también contra entrega espera la confirmación en Ventas en línea.
        return new Saved(id, null, null, null);
    }

    // ------------------------------------------------------------------ para el asesor (Ventas en línea)

    public List<Map<String, Object>> list(String status) {
        if (!settings.tablesReady() || !tableExists()) {
            return List.of();
        }
        String st = status == null || status.isBlank() ? "BORRADOR" : status.trim().toUpperCase();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT o.id, o.contact_id, o.phone, o.status, o.payment_method, "
                + "o.customer_name, o.data, o.total, o.test_mode, o.online_sale_id, o.reference, o.note, o.error, o.created_at, "
                + "o.resolved_at, s.sale_number, (SELECT MAX(m.created_at) FROM wa_message m WHERE m.source_type = '"
                + SOURCE_ORDER + "' AND m.source_id = o.id AND m.purpose = '" + P_ASK_PAY + "') AS asked_at "
                + "FROM wa_order o LEFT JOIN online_sale s ON s.id = o.online_sale_id "
                + "WHERE o.status = ? ORDER BY o.created_at DESC LIMIT 100", st);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>(r);
            try {
                m.put("data", JSON.readValue(String.valueOf(r.get("data")), Map.class));
            } catch (Exception ex) {
                m.put("data", Map.of());
            }
            out.add(m);
        }
        return out;
    }

    /**
     * El asesor confirma el pago: crea la venta en línea. reference = número de boleta o de autorización de VisaLink
     * (obligatorio salvo contra entrega). method permite corregir la forma de pago si el cliente cambió de idea.
     */
    public Map<String, Object> confirm(long id, String method, String reference) throws BusinessException {
        Map<String, Object> row = row(id);
        String chosen = method == null || method.isBlank() ? String.valueOf(row.get("payment_method")) : method.trim().toUpperCase();
        if (!METHODS.contains(chosen)) {
            throw new BusinessException("Forma de pago no válida.");
        }
        String ref = reference == null ? "" : reference.trim();
        if (!"CONTRA_ENTREGA".equals(chosen) && ref.isEmpty()) {
            throw new BusinessException("DEPOSITO".equals(chosen)
                    ? "Escribe el número de boleta o de la transferencia." : "Escribe el número de autorización de VisaLink.");
        }
        // Solo uno lo confirma: si dos asesores le dan a la vez, el segundo recibe el aviso.
        int taken = jdbc.update("UPDATE wa_order SET status = 'CREANDO' WHERE id = ? AND status = 'BORRADOR'", id);
        if (taken == 0) {
            throw new BusinessException("Este pedido ya fue confirmado o descartado. Actualiza la lista.");
        }
        WaBotTools.BotOrder order;
        try {
            order = JSON.readValue(String.valueOf(row.get("data")), WaBotTools.BotOrder.class);
        } catch (Exception ex) {
            jdbc.update("UPDATE wa_order SET status = 'BORRADOR' WHERE id = ?", id);
            throw new BusinessException("No se pudo leer el pedido: " + ex.getMessage());
        }
        try {
            OnlineSaleResponse sale = createSale(id, order, chosen, ref.isEmpty() ? null : cut(ref, 80));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("orderId", id);
            out.put("saleId", sale.getId());
            out.put("saleNumber", sale.getSaleNumber());
            out.put("customerTold", tellConfirmed(row, order, chosen));
            return out;
        } catch (Exception ex) {
            jdbc.update("UPDATE wa_order SET status = 'BORRADOR', error = ? WHERE id = ?", ex.getMessage(), id);
            throw new BusinessException("No se pudo crear la venta: " + ex.getMessage());
        }
    }

    /**
     * El asesor le pide al cliente, desde la tarjeta del pedido, el número de boleta o transferencia (o la autorización
     * de la tarjeta) que nunca mandó. Va como plantilla; si Meta no la tiene aprobada sale como mensaje normal cuando
     * el cliente escribió hace menos de 24 h. Si no se puede mandar, dice por qué.
     */
    public void askPayment(long id) throws BusinessException {
        Map<String, Object> row = row(id);
        if (!"BORRADOR".equals(row.get("status"))) {
            throw new BusinessException("Este pedido ya fue confirmado o descartado. Actualiza la lista.");
        }
        String method = String.valueOf(row.get("payment_method"));
        if ("CONTRA_ENTREGA".equals(method)) {
            throw new BusinessException("Este pedido es contra entrega: no hay boleta que pedir.");
        }
        if ("OFF".equals(settings.sendMode())) {
            throw new BusinessException("El envío de WhatsApp está apagado (Marketing > WhatsApp > Configuración).");
        }
        Map<String, Object> contact = row.get("contact_id") instanceof Number n ? store.contact(n.longValue()) : null;
        if (contact == null || contact.get("phone") == null) {
            throw new BusinessException("Este pedido no tiene un chat de WhatsApp al cual escribirle.");
        }
        if (contact.get("blocked_at") != null || contact.get("opt_out_at") != null) {
            throw new BusinessException("Este cliente pidió no recibir mensajes o está bloqueado.");
        }
        long contactId = ((Number) contact.get("id")).longValue();
        Integer recent = jdbc.queryForObject("SELECT COUNT(*) FROM wa_message WHERE source_type = ? AND source_id = ? "
                        + "AND purpose = ? AND created_at > ?", Integer.class, SOURCE_ORDER, id, P_ASK_PAY,
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now().minusMinutes(10)));
        if (recent != null && recent > 0) {
            throw new BusinessException("Ya se le pidió hace un momento. Espera unos minutos antes de volver a pedirlo.");
        }
        // Sin plantilla aprobada solo llega si el cliente escribió en las últimas 24 h (mensaje normal).
        String notReady = templates.notReady("ASK_PAY");
        if (notReady != null) {
            Object last = contact.get("last_inbound_at");
            boolean open = last instanceof java.sql.Timestamp ts
                    && ts.toLocalDateTime().isAfter(java.time.LocalDateTime.now().minusHours(23).minusMinutes(50));
            if (!open) {
                throw new BusinessException(notReady + " Y el cliente no ha escrito en las últimas 24 horas, así que "
                        + "WhatsApp no deja mandarle un mensaje normal.");
            }
        }
        String name = row.get("customer_name") == null ? "" : String.valueOf(row.get("customer_name")).trim().split("\\s+")[0];
        java.math.BigDecimal total = row.get("total") instanceof java.math.BigDecimal t ? t : java.math.BigDecimal.ZERO;
        List<String> params = List.of(name.isEmpty() ? "cliente" : name, WaKioskRemarketingService.money(total),
                "DEPOSITO".equals(method) ? "número de boleta o de transferencia" : "número de autorización de tu pago con tarjeta");
        try {
            store.enqueue(WaStore.Draft.builder()
                    .contactId(contactId).phone(String.valueOf(contact.get("phone")))
                    .channel(contact.get("last_channel") == null ? WaStore.CH_VENTA_LINEA : String.valueOf(contact.get("last_channel")))
                    .purpose(P_ASK_PAY).msgType("TEMPLATE")
                    .templateName(settings.get(WaSettingsService.STORE_ASK_PAY_TEMPLATE))
                    .templateLang(settings.get(WaSettingsService.STORE_TEMPLATE_LANG))
                    .templateParams(JSON.writeValueAsString(params))
                    .body(WaStoreTemplateService.render(
                            WaStoreTemplateService.text(settings, WaSettingsService.STORE_ASK_PAY_TEMPLATE_TEXT), params))
                    .sourceType(SOURCE_ORDER).sourceId(id)
                    .createdBy(securityUtil.getCurrentUserId())
                    .build());
        } catch (Exception ex) {
            throw new BusinessException("No se pudo poner el mensaje en cola: " + ex.getMessage());
        }
    }

    /**
     * Le avisa al cliente por el chat que su pedido quedó confirmado: es el único momento en que se le dice
     * «confirmado». false si no se le pudo escribir (pasaron las 24 h, modo de prueba, sin contacto).
     */
    private boolean tellConfirmed(Map<String, Object> row, WaBotTools.BotOrder order, String method) {
        try {
            if (!(row.get("contact_id") instanceof Number contactId)) {
                return false;
            }
            Map<String, Object> contact = store.contact(contactId.longValue());
            if (contact == null || contact.get("phone") == null) {
                return false;
            }
            String phone = String.valueOf(contact.get("phone"));
            String channel = contact.get("last_channel") == null ? WaStore.CH_VENTA_LINEA : String.valueOf(contact.get("last_channel"));
            if (contact.get("blocked_at") != null) {
                return false;
            }
            chatbot.getObject().replyNow(contactId.longValue(), phone, channel, confirmedText(order, method));
            return true;
        } catch (Exception ex) {
            log.warn("Pedido del bot {}: no se pudo avisar al cliente que quedó confirmado: {}", row.get("id"), ex.getMessage());
            return false;
        }
    }

    static String confirmedText(WaBotTools.BotOrder order, String method) {
        String name = order.customerName() == null ? "" : order.customerName().trim().split("\\s+")[0];
        String hello = name.isEmpty() ? "¡Listo!" : "¡Listo, " + name + "!";
        String total = WaKioskRemarketingService.money(order.total());
        if ("CONTRA_ENTREGA".equals(method)) {
            return hello + " ✅ Tu pedido quedó confirmado. Pagas " + total + " en efectivo cuando lo recibas. "
                    + "Te avisamos por aquí cuando vaya en camino 📦";
        }
        return hello + " ✅ Ya validamos tu pago y tu pedido quedó confirmado por " + total + ". "
                + "Te avisamos por aquí cuando vaya en camino 📦";
    }

    /** Pedidos del bot de este chat que siguen por confirmar (para confirmarlos desde la conversación). */
    public List<Map<String, Object>> pendingFor(long contactId) {
        try {
            if (!tableExists()) {
                return List.of();
            }
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, payment_method, customer_name, data, total, test_mode, "
                    + "error, created_at FROM wa_order WHERE contact_id = ? AND status = 'BORRADOR' ORDER BY id DESC LIMIT 5", contactId);
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> r : rows) {
                Map<String, Object> m = new LinkedHashMap<>(r);
                m.remove("data");
                List<String> items = new ArrayList<>();
                try {
                    WaBotTools.BotOrder order = JSON.readValue(String.valueOf(r.get("data")), WaBotTools.BotOrder.class);
                    for (WaBotTools.BotOrderItem it : order.items()) {
                        items.add(it.quantity() + " × " + it.name() + (it.colorName() == null ? "" : " " + it.colorName())
                                + (it.size() == null || it.size().isBlank() ? "" : " talla " + it.size()));
                    }
                } catch (Exception ignored) {
                    // pedido viejo con otro formato: se muestra sin el detalle
                }
                m.put("items", items);
                out.add(m);
            }
            return out;
        } catch (Exception ex) {
            log.warn("No se pudieron leer los pedidos por confirmar del contacto {}: {}", contactId, ex.getMessage());
            return List.of();
        }
    }

    /**
     * Para el prompt del bot: en qué va cada pedido reciente de este cliente. Mientras un asesor no lo confirme, el bot
     * no puede decir «confirmado» ni «pago recibido». null si no tiene pedidos recientes.
     */
    public String botContext(long contactId) {
        try {
            if (!tableExists()) {
                return null;
            }
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT o.status, o.payment_method, o.total, o.created_at, "
                    + "s.sale_number FROM wa_order o LEFT JOIN online_sale s ON s.id = o.online_sale_id "
                    + "WHERE o.contact_id = ? AND o.created_at > NOW() - INTERVAL '10 days' ORDER BY o.id DESC LIMIT 3", contactId);
            if (rows.isEmpty()) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            for (Map<String, Object> r : rows) {
                String method = switch (String.valueOf(r.get("payment_method"))) {
                    case "DEPOSITO" -> "depósito o transferencia";
                    case "VISALINK" -> "tarjeta por VisaLink";
                    default -> "contra entrega";
                };
                sb.append("- Pedido del ").append(String.valueOf(r.get("created_at")).substring(0, 10)).append(" por ")
                        .append(WaKioskRemarketingService.money((java.math.BigDecimal) r.get("total"))).append(" (").append(method)
                        .append("): ");
                switch (String.valueOf(r.get("status"))) {
                    case "VENTA_CREADA" -> sb.append("CONFIRMADO por un asesor")
                            .append(r.get("sale_number") == null ? "" : " (venta " + r.get("sale_number") + ")").append('.');
                    case "DESCARTADO" -> sb.append("no se concretó.");
                    default -> sb.append("REGISTRADO, TODAVÍA SIN CONFIRMAR. ").append("CONTRA_ENTREGA".equals(r.get("payment_method"))
                            ? "Falta que un asesor lo revise." : "Falta que un asesor valide el número del pago.");
                }
                sb.append('\n');
            }
            sb.append("Mientras un pedido diga SIN CONFIRMAR nunca digas «confirmado», «pago recibido» ni «ya está en proceso»: "
                    + "di que está registrado y que un asesor le confirma por aquí. Si manda el número de boleta, de "
                    + "transferencia o de autorización, o la foto del comprobante, agradécele y dile que un asesor lo valida "
                    + "y le confirma; tú no puedes validarlo.");
            return sb.toString();
        } catch (Exception ex) {
            return null;
        }
    }

    /**
     * Pedidos de la página de este cliente que venta en línea todavía no confirma (se le escribió por este chat al
     * entrar el pedido). Va al contexto del bot para que sepa qué contestar si manda su autorización o un «sí».
     */
    public String storeOrderContext(long contactId) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT p.store_order_id, p.total, "
                    + "(p.data LIKE '%\"paymentMethod\":\"CONTRA_ENTREGA\"%') AS cod FROM store_pending_order p "
                    + "WHERE p.status IN ('PENDIENTE', 'CREANDO') AND EXISTS (SELECT 1 FROM wa_message m WHERE m.contact_id = ? "
                    + "AND m.purpose = 'PEDIDO_WEB' AND STRPOS(COALESCE(m.body, ''), p.store_order_id) > 0) "
                    + "ORDER BY p.id DESC LIMIT 3", contactId);
            if (rows.isEmpty()) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            for (Map<String, Object> r : rows) {
                sb.append("- Pedido ").append(r.get("store_order_id")).append(" hecho en fossilescorp.com por ")
                        .append(WaKioskRemarketingService.money((java.math.BigDecimal) r.get("total")));
                if (Boolean.TRUE.equals(r.get("cod"))) {
                    sb.append(" (contra entrega): RECIBIDO, TODAVÍA SIN CONFIRMAR. Por este chat se le pidió confirmar que "
                            + "sus datos y dirección están bien.\n");
                } else {
                    sb.append(" (ya pagado con tarjeta): RECIBIDO, TODAVÍA SIN CONFIRMAR. Por este chat se le pidió el número "
                            + "de autorización que aparece en su comprobante de pago.\n");
                }
            }
            sb.append("Si manda el número de autorización, la foto del comprobante o confirma con un «sí», agradécele y dile "
                    + "que un asesor lo valida y le confirma por aquí en breve; tú no puedes validarlo, así que no digas "
                    + "«confirmado» ni «ya va en camino». No le vuelvas a pedir lo que ya mandó. Si no encuentra el número, "
                    + "dile que viene en el comprobante que le llegó al pagar y que también puede mandar una foto. Si quiere "
                    + "cambiar la dirección, un producto o cancelar, toma nota de lo que pide y dile que un asesor lo atiende "
                    + "por aquí. No le ofrezcas otros productos en esta respuesta.");
            return sb.toString();
        } catch (Exception ex) {
            return null; // sin la tabla de pedidos por confirmar no hay nada que decir
        }
    }

    public void discard(long id, String reason) throws BusinessException {
        row(id);
        int n = jdbc.update("UPDATE wa_order SET status = 'DESCARTADO', note = ?, resolved_at = NOW(), resolved_by = ? "
                + "WHERE id = ? AND status = 'BORRADOR'", reason == null ? null : reason.trim(), securityUtil.getCurrentUserId(), id);
        if (n == 0) {
            throw new BusinessException("Este pedido ya fue confirmado o descartado. Actualiza la lista.");
        }
    }

    // ------------------------------------------------------------------ crear la venta

    private OnlineSaleResponse createSale(long orderId, WaBotTools.BotOrder order, String method, String reference) {
        List<OnlineSaleRequest.SaleItemRequest> items = new ArrayList<>();
        List<String> colorsWithoutId = new ArrayList<>();
        for (WaBotTools.BotOrderItem it : order.items()) {
            items.add(OnlineSaleRequest.SaleItemRequest.builder()
                    .productId(it.productId())
                    .productCode(it.code())
                    .productName(it.name())
                    .colorId(it.colorId())
                    .colorName(it.colorName())
                    .size(it.size())
                    .quantity(it.quantity())
                    .unitPrice(it.unitPrice())
                    .build());
            if (it.colorId() == null && it.colorName() != null) {
                colorsWithoutId.add(it.name() + " " + it.colorName());
            }
        }
        StringBuilder obs = new StringBuilder("Pedido del bot de WhatsApp #").append(orderId).append('.');
        if (order.directions() != null) {
            obs.append(" Indicaciones: ").append(order.directions()).append('.');
        }
        if (order.notes() != null) {
            obs.append(" Notas: ").append(order.notes()).append('.');
        }
        if ("VERIFICADO".equals(order.nitStatus()) && order.invoiceName() != null) {
            obs.append(" Factura a nombre de ").append(order.invoiceName()).append(" (NIT verificado en SAT).");
        } else if ("SIN_VERIFICAR".equals(order.nitStatus())) {
            obs.append(" NIT sin verificar en SAT: revisarlo antes de facturar.");
        }
        if (!colorsWithoutId.isEmpty()) {
            obs.append(" Color a revisar: ").append(String.join(", ", colorsWithoutId)).append('.');
        }
        String address = order.address();
        if (order.department() != null) {
            address = (address == null ? "" : address + ", ") + order.department();
        }
        String paymentMethod = switch (method) {
            case "DEPOSITO" -> "DEPOSITO_LISTO";
            case "VISALINK" -> "VISALINK_PAGADO";
            default -> "CONTRA_ENTREGA";
        };
        String channel = settings.get(WaSettingsService.ORDER_SOCIAL_NETWORK).trim();
        OnlineSaleRequest req = OnlineSaleRequest.builder()
                .customerName(order.customerName())
                .address(address)
                .phone(localPhone(order.phone() != null ? order.phone() : phoneOf(orderId)))
                .phone2(localPhone(order.phone2()))
                .packaging(order.giftWrap())
                .paymentMethod(paymentMethod)
                .paymentAuthorization(reference)
                // Envío en 0 = va junto con un pedido anterior sin despachar: que la venta no le ponga Q30/Q15.
                .shippingCost(order.shipping() != null && order.shipping().signum() == 0 ? java.math.BigDecimal.ZERO : null)
                .invoiceTaxId(order.nit() == null || order.nit().isBlank() ? "CF" : order.nit())
                .email(order.email())
                .socialNetwork(channel.isEmpty() ? "WHATSAPP" : channel)
                .saleDate(LocalDate.now(GT))
                .observations(obs.toString())
                .items(items)
                .promotionName(order.promotionName())
                .promotionDiscount(order.promotionDiscount() != null && order.promotionDiscount().signum() > 0
                        ? order.promotionDiscount() : null)
                .build();
        OnlineSaleResponse sale = onlineSales.create(req);
        jdbc.update("UPDATE wa_order SET status = 'VENTA_CREADA', payment_method = ?, online_sale_id = ?, reference = ?, "
                        + "error = NULL, resolved_at = ?, resolved_by = ? WHERE id = ?",
                method, sale.getId(), reference, java.sql.Timestamp.valueOf(java.time.LocalDateTime.now()),
                securityUtil.getCurrentUserId(), orderId);
        return sale;
    }

    private String phoneOf(long orderId) {
        List<String> phones = jdbc.queryForList("SELECT phone FROM wa_order WHERE id = ?", String.class, orderId);
        return phones.isEmpty() ? null : phones.get(0);
    }

    /** Ventas en línea guarda el celular de 8 dígitos: 50255551234 → 55551234. */
    static String localPhone(String phone) {
        if (phone == null) {
            return null;
        }
        String digits = phone.replaceAll("[^0-9]", "");
        if (digits.length() == 11 && digits.startsWith("502")) {
            return digits.substring(3);
        }
        return digits.isEmpty() ? null : digits;
    }

    private Map<String, Object> row(long id) throws BusinessException {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM wa_order WHERE id = ?", id);
        if (rows.isEmpty()) {
            throw new BusinessException("No existe ese pedido.");
        }
        return rows.get(0);
    }

    private boolean tableExists() {
        Boolean exists = jdbc.queryForObject("SELECT to_regclass('wa_order') IS NOT NULL", Boolean.class);
        return Boolean.TRUE.equals(exists);
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
