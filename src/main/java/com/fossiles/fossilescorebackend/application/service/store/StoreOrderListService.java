package com.fossiles.fossilescorebackend.application.service.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.dto.store.StoreOrderDtos.ImportResult;
import com.fossiles.fossilescorebackend.application.dto.store.StoreOrderDtos.LegacyOrder;
import com.fossiles.fossilescorebackend.application.dto.store.StoreOrderDtos.OrderLine;
import com.fossiles.fossilescorebackend.application.dto.store.StoreOrderDtos.OrderPage;
import com.fossiles.fossilescorebackend.application.dto.store.StoreOrderDtos.OrderRow;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaAccessGuard;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pedidos de la tienda en línea. Los de la página nueva son ventas en línea ligadas por {@code store_order}. Los de la
 * página anterior (PHP) son solo consulta: viven en {@code store_legacy_order} y no crean ventas, inventario ni cobros.
 */
@Service
@RequiredArgsConstructor
public class StoreOrderListService {

    private static final int PAGE_SIZE = 25;
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");
    private static final Pattern CARD = Pattern.compile("Tarjeta terminada en (\\d{4})");
    private static final Pattern TRANSACTION = Pattern.compile("Transacción ([^ |]+)");
    private static final TypeReference<List<OrderLine>> LINES = new TypeReference<>() {
    };

    private final NamedParameterJdbcTemplate jdbc;
    private final WaAccessGuard guard;
    private final ObjectMapper mapper;

    /** Pedidos hechos en la página nueva, del más reciente al más viejo. */
    @Transactional(readOnly = true)
    public OrderPage storeOrders(String search, LocalDate from, LocalDate to, int page) throws BusinessException {
        guard.assertCanView();
        MapSqlParameterSource params = params(search, from, to, page);
        String where = " FROM store_order o JOIN online_sale s ON s.id = o.online_sale_id WHERE 1 = 1"
                + filter(search, from, to, "s.created_at",
                "o.store_order_id", "s.sale_number", "s.shipment_number", "s.customer_name", "s.phone", "s.email");
        List<OrderRow> rows = jdbc.query("SELECT o.store_order_id, s.*" + where
                + " ORDER BY s.created_at DESC, s.id DESC LIMIT :limit OFFSET :offset", params, (rs, i) -> storeRow(rs));
        Map<Long, List<OrderLine>> items = saleItems(rows.stream().map(OrderRow::getSaleId).toList());
        rows.forEach(r -> r.setItems(items.getOrDefault(r.getSaleId(), List.of())));
        return page(rows, where, "CASE WHEN s.status IN ('CANCELADO', 'ANULADA', 'DEVOLUCION') THEN 0 ELSE s.total_amount END", params, page);
    }

    /** Pedidos importados de la página anterior. */
    @Transactional(readOnly = true)
    public OrderPage legacyOrders(String search, LocalDate from, LocalDate to, int page) throws BusinessException {
        guard.assertCanView();
        MapSqlParameterSource params = params(search, from, to, page);
        String where = " FROM store_legacy_order o WHERE 1 = 1"
                + filter(search, from, to, "o.ordered_at", "o.order_number", "o.customer_name", "o.phone", "o.email");
        List<OrderRow> rows = jdbc.query("SELECT o.*" + where
                + " ORDER BY o.ordered_at DESC NULLS LAST, o.id DESC LIMIT :limit OFFSET :offset", params, (rs, i) -> legacyRow(rs));
        rows.forEach(this::matchSale);
        return page(rows, where, "o.total", params, page);
    }

    /** Guarda los pedidos viejos. Se puede repetir: los que ya están no se tocan. */
    @Transactional(rollbackFor = Exception.class)
    public ImportResult importLegacy(List<LegacyOrder> orders) throws BusinessException {
        guard.assertCanEdit();
        int imported = 0;
        for (LegacyOrder o : orders) {
            imported += jdbc.update("INSERT INTO store_legacy_order (order_number, ordered_at, customer_name, phone, email, nit, "
                            + "address, notes, authorization_code, transaction_id, subtotal, shipping, discount, total, items, created_at, created_by) "
                            + "VALUES (:number, :date, :customer, :phone, :email, :nit, :address, :notes, :auth, :tx, :subtotal, "
                            + ":shipping, :discount, :total, :items, :now, :user) ON CONFLICT DO NOTHING",
                    new MapSqlParameterSource()
                            .addValue("number", o.getOrderNumber().trim())
                            .addValue("date", timestamp(o.getDate()), java.sql.Types.TIMESTAMP)
                            .addValue("customer", text(o.getCustomerName()))
                            .addValue("phone", text(o.getPhone()))
                            .addValue("email", text(o.getEmail()))
                            .addValue("nit", text(o.getNit()))
                            .addValue("address", text(o.getAddress()))
                            .addValue("notes", text(o.getNotes()))
                            .addValue("auth", text(o.getAuthorization()))
                            .addValue("tx", text(o.getTransactionId()))
                            .addValue("subtotal", o.getSubtotal())
                            .addValue("shipping", o.getShipping())
                            .addValue("discount", o.getDiscount())
                            .addValue("total", o.getTotal())
                            .addValue("items", json(o.getItems() == null ? List.of() : o.getItems()))
                            .addValue("now", Timestamp.valueOf(GuatemalaDateTime.now()))
                            .addValue("user", guard.currentUserId()));
        }
        return new ImportResult(imported, orders.size() - imported);
    }

    // ─── Consulta ───────────────────────────────────────────────────

    private static MapSqlParameterSource params(String search, LocalDate from, LocalDate to, int page) {
        String term = search == null ? "" : search.trim().toLowerCase(Locale.ROOT);
        return new MapSqlParameterSource()
                .addValue("q", "%" + term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%")
                .addValue("from", from == null ? null : Timestamp.valueOf(from.atStartOfDay()))
                .addValue("to", to == null ? null : Timestamp.valueOf(to.plusDays(1).atStartOfDay()))
                .addValue("limit", PAGE_SIZE)
                .addValue("offset", Math.max(0, page) * (long) PAGE_SIZE);
    }

    private static String filter(String search, LocalDate from, LocalDate to, String dateColumn, String... columns) {
        StringBuilder sql = new StringBuilder();
        if (from != null) {
            sql.append(" AND ").append(dateColumn).append(" >= :from");
        }
        if (to != null) {
            sql.append(" AND ").append(dateColumn).append(" < :to");
        }
        if (search != null && !search.isBlank()) {
            List<String> parts = new ArrayList<>();
            for (String column : columns) {
                parts.add("LOWER(" + column + ") LIKE :q");
            }
            sql.append(" AND (").append(String.join(" OR ", parts)).append(")");
        }
        return sql.toString();
    }

    private OrderPage page(List<OrderRow> rows, String where, String amountColumn, MapSqlParameterSource params, int page) {
        return jdbc.queryForObject("SELECT COUNT(*) AS n, COALESCE(SUM(" + amountColumn + "), 0) AS amount" + where, params,
                (rs, i) -> OrderPage.builder().rows(rows).total(rs.getLong("n")).amount(rs.getBigDecimal("amount"))
                        .page(Math.max(0, page)).pageSize(PAGE_SIZE).build());
    }

    private static OrderRow storeRow(ResultSet rs) throws SQLException {
        String notes = rs.getString("observations");
        return OrderRow.builder()
                .orderNumber(rs.getString("store_order_id"))
                .date(date(rs.getTimestamp("created_at")))
                .saleId(rs.getLong("id"))
                .saleNumber(rs.getString("sale_number"))
                .shipmentNumber(rs.getString("shipment_number"))
                .status(rs.getString("status"))
                .customerName(rs.getString("customer_name"))
                .phone(rs.getString("phone"))
                .email(rs.getString("email"))
                .nit(rs.getString("invoice_tax_id"))
                .address(rs.getString("address"))
                .paymentMethod(rs.getString("payment_method"))
                .authorization(rs.getString("payment_authorization"))
                .transactionId(group(TRANSACTION, notes))
                .cardLast4(group(CARD, notes))
                .promotionName(rs.getString("promotion_name"))
                .discount(rs.getBigDecimal("promotion_discount"))
                .notes(notes)
                .subtotal(rs.getBigDecimal("net_amount"))
                .shipping(rs.getBigDecimal("shipping_cost"))
                .total(rs.getBigDecimal("total_amount"))
                .build();
    }

    private OrderRow legacyRow(ResultSet rs) throws SQLException {
        return OrderRow.builder()
                .orderNumber(rs.getString("order_number"))
                .date(date(rs.getTimestamp("ordered_at")))
                .customerName(rs.getString("customer_name"))
                .phone(rs.getString("phone"))
                .email(rs.getString("email"))
                .nit(rs.getString("nit"))
                .address(rs.getString("address"))
                .paymentMethod("TARJETA_PAGADO")
                .authorization(rs.getString("authorization_code"))
                .transactionId(rs.getString("transaction_id"))
                .notes(rs.getString("notes"))
                .subtotal(rs.getBigDecimal("subtotal"))
                .shipping(rs.getBigDecimal("shipping"))
                .discount(rs.getBigDecimal("discount"))
                .total(rs.getBigDecimal("total"))
                .items(lines(rs.getString("items")))
                .build();
    }

    /**
     * Busca si el equipo ya había ingresado ese pedido a mano: venta en línea con el mismo teléfono, del mismo día a 10 días
     * después. Es una pista para revisar, no una liga guardada.
     */
    private void matchSale(OrderRow row) {
        String digits = row.getPhone() == null ? "" : row.getPhone().replaceAll("\\D", "");
        if (digits.length() < 8 || row.getDate() == null) {
            return;
        }
        LocalDate day = LocalDateTime.parse(row.getDate(), MINUTE).toLocalDate();
        jdbc.query("SELECT id, sale_number, shipment_number, status FROM online_sale WHERE sale_date BETWEEN :from AND :to "
                        + "AND REPLACE(REPLACE(REPLACE(phone, ' ', ''), '-', ''), '.', '') LIKE :phone "
                        + "AND id NOT IN (SELECT online_sale_id FROM store_order) ORDER BY sale_date, id LIMIT 1",
                new MapSqlParameterSource()
                        .addValue("from", java.sql.Date.valueOf(day))
                        .addValue("to", java.sql.Date.valueOf(day.plusDays(10)))
                        .addValue("phone", "%" + digits.substring(digits.length() - 8)),
                rs -> {
                    row.setSaleId(rs.getLong("id"));
                    row.setSaleNumber(rs.getString("sale_number"));
                    row.setShipmentNumber(rs.getString("shipment_number"));
                    row.setStatus(rs.getString("status"));
                });
    }

    private Map<Long, List<OrderLine>> saleItems(List<Long> saleIds) {
        Map<Long, List<OrderLine>> out = new HashMap<>();
        if (saleIds.isEmpty()) {
            return out;
        }
        jdbc.query("SELECT online_sale_id, product_name, color_name, size, quantity, unit_price FROM online_sale_item "
                        + "WHERE online_sale_id IN (:ids) ORDER BY id",
                new MapSqlParameterSource("ids", saleIds),
                rs -> {
                    out.computeIfAbsent(rs.getLong("online_sale_id"), k -> new ArrayList<>()).add(OrderLine.builder()
                            .name(rs.getString("product_name"))
                            .color(rs.getString("color_name"))
                            .size(rs.getString("size"))
                            .quantity(rs.getInt("quantity"))
                            .unitPrice(rs.getBigDecimal("unit_price"))
                            .build());
                });
        return out;
    }

    // ─── Conversión ─────────────────────────────────────────────────

    private static String date(Timestamp value) {
        return value == null ? null : value.toLocalDateTime().format(MINUTE);
    }

    private static Timestamp timestamp(String value) throws BusinessException {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Timestamp.valueOf(LocalDateTime.parse(value.trim()));
        } catch (DateTimeParseException e) {
            throw new BusinessException("Fecha de pedido inválida: " + value);
        }
    }

    private static String group(Pattern pattern, String value) {
        Matcher m = pattern.matcher(value == null ? "" : value);
        return m.find() ? m.group(1) : null;
    }

    private static String text(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private String json(List<OrderLine> items) {
        try {
            return mapper.writeValueAsString(items);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("No se pudieron guardar los productos del pedido.", e);
        }
    }

    private List<OrderLine> lines(String json) {
        try {
            return json == null ? List.of() : mapper.readValue(json, LINES);
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }
}
