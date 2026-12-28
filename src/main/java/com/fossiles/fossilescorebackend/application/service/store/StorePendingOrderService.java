package com.fossiles.fossilescorebackend.application.service.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.TrackingResponse;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderItem;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderRequest;
import com.fossiles.fossilescorebackend.application.dto.store.StoreDtos.OrderResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaOnlineCodeService;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaStoreOrderNotifier;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pedidos de la página (con tarjeta o contra entrega) que esperan que venta en línea los confirme con el cliente.
 * Mientras tanto no son venta: no aparecen en el listado, no apartan inventario ni gastan correlativo. Con tarjeta, el
 * asesor le pide al cliente su número de autorización y debe coincidir con el del cobro. Al confirmarlos se crean como
 * cualquier pedido de la página. La tabla {@code store_pending_order} se lee con SQL directo; si no existe, los pedidos
 * entran directo como antes.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StorePendingOrderService {

    static final String PENDING = "PENDIENTE";
    static final String CREATING = "CREANDO";
    static final String CONFIRMED = "CONFIRMADO";
    static final String DISCARDED = "DESCARTADO";

    private final NamedParameterJdbcTemplate jdbc;
    private final StoreOrderService orders;
    private final WaOnlineCodeService onlineCodes;
    private final SecurityUtil securityUtil;
    private final ObjectMapper mapper;
    private final WaStoreOrderNotifier notifier;
    private final StoreEmailService emails;

    // ─── Desde la tienda ────────────────────────────────────────────

    /** true si este pedido debe esperar confirmación en vez de crear la venta ahora. */
    public boolean mustWait(OrderRequest req) {
        return tableReady() && orders.findExisting(req.getStoreOrderId().trim()).isEmpty();
    }

    /** Guarda el pedido en espera. El mismo pedido enviado dos veces no se duplica. */
    public OrderResponse hold(OrderRequest req) {
        String payload;
        try {
            payload = mapper.writeValueAsString(req);
        } catch (Exception e) {
            throw new IllegalStateException("No se pudo guardar el pedido en espera", e);
        }
        BigDecimal total = req.getShippingCost() == null ? BigDecimal.ZERO : req.getShippingCost();
        for (OrderItem item : req.getItems()) {
            if (item.getUnitPrice() != null && item.getQuantity() != null) {
                total = total.add(item.getUnitPrice().multiply(BigDecimal.valueOf(item.getQuantity())));
            }
        }
        jdbc.update("INSERT INTO store_pending_order (store_order_id, status, customer_name, phone, total, data, created_at) "
                        + "VALUES (:order, :status, :name, :phone, :total, :data, :now) ON CONFLICT DO NOTHING",
                new MapSqlParameterSource("order", req.getStoreOrderId().trim())
                        .addValue("status", PENDING)
                        .addValue("name", cut(req.getCustomerName(), 200))
                        .addValue("phone", cut(req.getPhone(), 50))
                        .addValue("total", total)
                        .addValue("data", payload)
                        .addValue("now", Timestamp.valueOf(GuatemalaDateTime.now())));
        return OrderResponse.builder().pending(true).build();
    }

    /** Lo que ve el cliente en «Sigue tu pedido» mientras el pedido no es venta. */
    public TrackingResponse track(String orderNumber, String phone) {
        String digits = phone == null ? "" : phone.replaceAll("\\D", "");
        if (digits.length() < 8 || !tableReady()) {
            return TrackingResponse.builder().found(false).build();
        }
        List<TrackingResponse> rows = jdbc.query("SELECT store_order_id, status, created_at, note FROM store_pending_order "
                        + "WHERE UPPER(store_order_id) = :order AND status IN ('PENDIENTE', 'CREANDO', 'DESCARTADO') "
                        + "AND REPLACE(REPLACE(COALESCE(phone, ''), ' ', ''), '-', '') LIKE :phone",
                new MapSqlParameterSource("order", orderNumber.trim().toUpperCase())
                        .addValue("phone", "%" + digits.substring(digits.length() - 8)),
                (rs, i) -> TrackingResponse.builder()
                        .found(true)
                        .orderNumber(rs.getString("store_order_id"))
                        .status(DISCARDED.equals(rs.getString("status")) ? "DESCARTADO" : "POR_CONFIRMAR")
                        .reason(DISCARDED.equals(rs.getString("status")) ? rs.getString("note") : null)
                        .date(rs.getTimestamp("created_at").toLocalDateTime().toLocalDate().toString())
                        .items(List.of())
                        .build());
        return rows.isEmpty() ? TrackingResponse.builder().found(false).build() : rows.get(0);
    }

    // ─── Para venta en línea ────────────────────────────────────────

    public List<Map<String, Object>> list() {
        if (!tableReady()) {
            return List.of();
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, store_order_id, customer_name, phone, total, data, error, created_at "
                + "FROM store_pending_order WHERE status = 'PENDIENTE' ORDER BY created_at LIMIT 100", Map.of());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            // Llaves en minúscula: así llegan de PostgreSQL y así las espera la pantalla.
            Map<String, Object> m = new LinkedHashMap<>();
            row.forEach((k, v) -> m.put(k.toLowerCase(), v));
            m.remove("data");
            // La hora se guarda en hora de Guatemala: se manda sin zona para que la pantalla no le reste 6 horas.
            if (m.get("created_at") instanceof Timestamp created) {
                m.put("created_at", created.toLocalDateTime().toString());
            }
            try {
                OrderRequest req = mapper.readValue(String.valueOf(row.get("data")), OrderRequest.class);
                m.put("paid", !StoreOrderService.isCashOnDelivery(req));
                m.put("cardLast4", req.getCardLast4());
                m.put("address", join(req.getAddress(), req.getDepartment()));
                m.put("notes", req.getNotes());
                m.put("nit", req.getNit());
                m.put("email", req.getEmail());
                m.put("giftWrap", Boolean.TRUE.equals(req.getGiftWrap()));
                m.put("shipping", req.getShippingCost());
                m.put("promotion", StoreOrderService.discountName(req));
                m.put("items", lines(req.getItems()));
                // Lo que el cliente ya contestó por WhatsApp; el asesor solo revisa y confirma.
                m.putAll(notifier.customerReply(String.valueOf(row.get("store_order_id")),
                        !StoreOrderService.isCashOnDelivery(req), req.getPaymentAuthorization()));
            } catch (Exception e) {
                m.put("items", List.of());
            }
            out.add(m);
        }
        return out;
    }

    /**
     * Venta en línea ya habló con el cliente: se crea la venta. Con tarjeta hay que escribir el número de autorización
     * que dicta el cliente, y debe ser el mismo del cobro. Solo uno la confirma.
     */
    public Map<String, Object> confirm(long id, String authorization) throws BusinessException {
        Map<String, Object> row = row(id);
        OrderRequest stored;
        try {
            stored = mapper.readValue(String.valueOf(row.get("data")), OrderRequest.class);
        } catch (Exception e) {
            throw new BusinessException("No se pudo leer el pedido: " + e.getMessage());
        }
        if (!StoreOrderService.isCashOnDelivery(stored)) {
            String typed = code(authorization);
            if (typed.isEmpty()) {
                throw new BusinessException("Escribe el número de autorización que te dé el cliente.");
            }
            String charged = code(stored.getPaymentAuthorization());
            if (!charged.isEmpty() && !charged.equals(typed)) {
                throw new BusinessException("Ese número no coincide con la autorización del cobro. Pídeselo de nuevo al cliente.");
            }
        }
        if (take(id) == 0) {
            throw new BusinessException("Este pedido ya fue confirmado o descartado. Actualiza la lista.");
        }
        try {
            OrderRequest req = stored;
            OrderResponse sale = orders.placeOrder(req);
            jdbc.update("UPDATE store_pending_order SET status = 'CONFIRMADO', online_sale_id = :sale, error = NULL, "
                            + "resolved_at = :now, resolved_by = :user WHERE id = :id",
                    new MapSqlParameterSource("sale", sale.getSaleId()).addValue("id", id)
                            .addValue("now", Timestamp.valueOf(GuatemalaDateTime.now()))
                            .addValue("user", securityUtil.getCurrentUserId()));
            registerCode(req, sale);
            // Avisos al cliente: cada uno revisa su propio ajuste y nunca tumba la confirmación.
            notifier.orderConfirmed(req);
            emails.orderConfirmed(req);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("saleId", sale.getSaleId());
            out.put("saleNumber", sale.getSaleNumber());
            return out;
        } catch (Exception e) {
            String message = e.getMessage() == null ? "error desconocido" : e.getMessage();
            jdbc.update("UPDATE store_pending_order SET status = 'PENDIENTE', error = :error WHERE id = :id",
                    new MapSqlParameterSource("error", cut(message, 500)).addValue("id", id));
            throw new BusinessException("No se pudo crear la venta: " + message);
        }
    }

    /** true si el pedido (todavía por confirmar) ya está pagado con tarjeta; de eso depende qué mensaje se le manda. */
    public boolean paidPending(long id) throws BusinessException {
        return !StoreOrderService.isCashOnDelivery(pendingRequest(id));
    }

    /** El bot le escribe al cliente pidiendo el número de autorización (tarjeta) o que confirme su dirección. */
    public void ask(long id) throws BusinessException {
        OrderRequest req = pendingRequest(id);
        String problem;
        try {
            problem = notifier.askNow(req);
        } catch (Exception e) {
            throw new BusinessException("No se pudo mandar el mensaje: " + e.getMessage());
        }
        if (problem != null) {
            throw new BusinessException(problem);
        }
    }

    private OrderRequest pendingRequest(long id) throws BusinessException {
        Map<String, Object> row = row(id);
        if (!PENDING.equals(String.valueOf(row.get("status")))) {
            throw new BusinessException("Este pedido ya fue confirmado o descartado. Actualiza la lista.");
        }
        try {
            return mapper.readValue(String.valueOf(row.get("data")), OrderRequest.class);
        } catch (Exception e) {
            throw new BusinessException("No se pudo leer el pedido: " + e.getMessage());
        }
    }

    public void discard(long id, String reason) throws BusinessException {
        Map<String, Object> row = row(id);
        int n = jdbc.update("UPDATE store_pending_order SET status = 'DESCARTADO', note = :note, resolved_at = :now, "
                        + "resolved_by = :user WHERE id = :id AND status = 'PENDIENTE'",
                new MapSqlParameterSource("note", reason == null ? null : cut(reason.trim(), 300)).addValue("id", id)
                        .addValue("now", Timestamp.valueOf(GuatemalaDateTime.now()))
                        .addValue("user", securityUtil.getCurrentUserId()));
        if (n == 0) {
            throw new BusinessException("Este pedido ya fue confirmado o descartado. Actualiza la lista.");
        }
        try {
            // Aviso al cliente (si está encendido): nunca tumba el descarte.
            OrderRequest discarded = mapper.readValue(String.valueOf(row.get("data")), OrderRequest.class);
            notifier.orderCancelled(discarded);
            emails.orderCancelled(discarded, reason);
        } catch (Exception e) {
            log.warn("Tienda: no se pudo avisar por correo del pedido descartado {}: {}", id, e.getMessage());
        }
    }

    // ─── Apoyo ──────────────────────────────────────────────────────

    private int take(long id) {
        return jdbc.update("UPDATE store_pending_order SET status = 'CREANDO' WHERE id = :id AND status = 'PENDIENTE'",
                new MapSqlParameterSource("id", id));
    }

    private void registerCode(OrderRequest req, OrderResponse sale) {
        if (req.getCustomerCode() == null || req.getCustomerCode().isBlank() || sale.getSaleId() == null) {
            return;
        }
        try {
            onlineCodes.registerStoreOrder(sale.getSaleId(), sale.getSaleNumber(), req.getCustomerCode(), req.getPhone(),
                    req.getCodeDiscount());
        } catch (RuntimeException e) {
            log.warn("Tienda: la venta {} quedó sin su código de cliente: {}", sale.getSaleNumber(), e.getMessage());
        }
    }

    /** Nombres de producto y color para mostrar el pedido; la venta los vuelve a resolver al crearse. */
    private List<Map<String, Object>> lines(List<OrderItem> items) {
        List<Long> productIds = items.stream().map(OrderItem::getProductId).filter(Objects::nonNull).distinct().toList();
        List<Long> colorIds = items.stream().map(OrderItem::getColorId).filter(Objects::nonNull).distinct().toList();
        Map<Long, String> products = new HashMap<>();
        Map<Long, String> colors = new HashMap<>();
        if (!productIds.isEmpty()) {
            jdbc.query("SELECT id, name FROM product WHERE id IN (:ids)", new MapSqlParameterSource("ids", productIds),
                    rs -> { products.put(rs.getLong("id"), rs.getString("name")); });
        }
        if (!colorIds.isEmpty()) {
            jdbc.query("SELECT id, name FROM colors WHERE id IN (:ids)", new MapSqlParameterSource("ids", colorIds),
                    rs -> { colors.put(rs.getLong("id"), rs.getString("name")); });
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (OrderItem item : items) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("name", products.getOrDefault(item.getProductId(), "Producto " + item.getProductId()));
            line.put("color", item.getColorId() == null ? null : colors.get(item.getColorId()));
            line.put("size", item.getSize());
            line.put("quantity", item.getQuantity());
            line.put("unitPrice", item.getUnitPrice());
            out.add(line);
        }
        return out;
    }

    private Map<String, Object> row(long id) throws BusinessException {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM store_pending_order WHERE id = :id",
                new MapSqlParameterSource("id", id));
        if (rows.isEmpty()) {
            throw new BusinessException("No existe ese pedido.");
        }
        return rows.get(0);
    }

    /** Sin la tabla (script sin correr) los pedidos contra entrega siguen entrando directo. */
    boolean tableReady() {
        try {
            jdbc.queryForObject("SELECT COUNT(*) FROM store_pending_order WHERE 1 = 0", Map.of(), Integer.class);
            return true;
        } catch (DataAccessException e) {
            return false;
        }
    }

    /** Autorización sin espacios ni guiones y en mayúsculas, para comparar lo que dicta el cliente. */
    static String code(String value) {
        return value == null ? "" : value.replaceAll("[^A-Za-z0-9]", "").toUpperCase();
    }

    private static String join(String a, String b) {
        return a == null ? b : (b == null ? a : a.trim() + ", " + b.trim());
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
