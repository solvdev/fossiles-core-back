package com.fossiles.fossilescorebackend.application.service.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.AbandonedRequest;
import com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.AbandonedRow;
import com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.CatalogReview;
import com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.ReviewRequest;
import com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.ReviewRow;
import com.fossiles.fossilescorebackend.application.dto.store.StoreCustomerDtos.TrackingResponse;
import com.fossiles.fossilescorebackend.application.dto.store.StoreOrderDtos.OrderLine;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.whatsapp.WaAccessGuard;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Seguimiento del pedido, reseñas y carritos sin pagar de la tienda en línea. Las tablas {@code store_review} y
 * {@code store_abandoned} se leen con SQL directo (sin entidad) para que el arranque no dependa de ellas.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StoreCustomerService {

    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");
    private static final TypeReference<List<OrderLine>> LINES = new TypeReference<>() {
    };
    /** Un carrito se deja de mostrar a los 30 días. */
    private static final int ABANDONED_DAYS = 30;

    private final NamedParameterJdbcTemplate jdbc;
    private final WaAccessGuard guard;
    private final ObjectMapper mapper;
    private final com.fossiles.fossilescorebackend.application.service.whatsapp.WaStoreOrderNotifier notifier;
    private final com.fossiles.fossilescorebackend.application.service.whatsapp.WaStoreTemplateService templates;

    // ─── Seguimiento (lo consulta el cliente) ───────────────────────

    /** Estado del pedido. Solo responde si el teléfono es el del pedido; si no, «no encontrado» sin más detalle. */
    @Transactional(readOnly = true)
    public TrackingResponse track(String orderNumber, String phone) {
        String digits = phone == null ? "" : phone.replaceAll("\\D", "");
        if (digits.length() < 8) {
            return TrackingResponse.builder().found(false).build();
        }
        List<TrackingResponse> found = jdbc.query("SELECT o.store_order_id, s.id, s.status, s.sale_date, s.shipping_carrier, "
                        + "s.guide_number, s.dispatched_at, s.observations FROM store_order o JOIN online_sale s ON s.id = o.online_sale_id "
                        + "WHERE UPPER(o.store_order_id) = :order "
                        + "AND REPLACE(REPLACE(REPLACE(COALESCE(s.phone, ''), ' ', ''), '-', ''), '.', '') LIKE :phone",
                new MapSqlParameterSource("order", orderNumber.trim().toUpperCase())
                        .addValue("phone", "%" + digits.substring(digits.length() - 8)),
                (rs, i) -> TrackingResponse.builder()
                        .found(true)
                        .orderNumber(rs.getString("store_order_id"))
                        .status(rs.getString("status"))
                        .date(rs.getDate("sale_date") == null ? null : rs.getDate("sale_date").toLocalDate().toString())
                        .carrier(rs.getString("shipping_carrier"))
                        .guideNumber(rs.getString("guide_number"))
                        .dispatchedAt(rs.getTimestamp("dispatched_at") == null ? null
                                : rs.getTimestamp("dispatched_at").toLocalDateTime().toLocalDate().toString())
                        .reason("ANULADA".equals(rs.getString("status"))
                                ? StoreEmailService.annulReason(rs.getString("observations")) : null)
                        .items(items(rs.getLong("id")))
                        .build());
        return found.isEmpty() ? TrackingResponse.builder().found(false).build() : found.get(0);
    }

    private List<OrderLine> items(long saleId) {
        return jdbc.query("SELECT product_name, color_name, size, quantity FROM online_sale_item WHERE online_sale_id = :id ORDER BY id",
                new MapSqlParameterSource("id", saleId),
                (rs, i) -> OrderLine.builder().name(rs.getString("product_name")).color(rs.getString("color_name"))
                        .size(rs.getString("size")).quantity(rs.getInt("quantity")).build());
    }

    // ─── Reseñas ────────────────────────────────────────────────────

    /** Guarda la reseña de un producto que sí viene en ese pedido. Queda pendiente hasta que alguien la apruebe. */
    @Transactional(rollbackFor = Exception.class)
    public String saveReview(ReviewRequest r) {
        String order = r.getStoreOrderId().trim();
        Integer bought = jdbc.queryForObject("SELECT COUNT(*) FROM store_order o JOIN online_sale_item i ON i.online_sale_id = o.online_sale_id "
                        + "WHERE o.store_order_id = :order AND i.product_id = :product",
                new MapSqlParameterSource("order", order).addValue("product", r.getProductId()), Integer.class);
        if (bought == null || bought == 0) {
            return "NOT_BOUGHT";
        }
        int saved = jdbc.update("INSERT INTO store_review (store_order_id, product_id, customer_name, rating, comment, status, created_at) "
                        + "VALUES (:order, :product, :name, :rating, :comment, 'PENDING', :now) ON CONFLICT DO NOTHING",
                new MapSqlParameterSource("order", order)
                        .addValue("product", r.getProductId())
                        .addValue("name", r.getCustomerName().trim())
                        .addValue("rating", r.getRating())
                        .addValue("comment", r.getComment() == null || r.getComment().isBlank() ? null : r.getComment().trim())
                        .addValue("now", Timestamp.valueOf(GuatemalaDateTime.now())));
        return saved == 1 ? "SAVED" : "EXISTS";
    }

    /** Reseñas aprobadas por producto, para el catálogo. Si la tabla aún no existe, la página sale sin reseñas. */
    @Transactional(readOnly = true)
    public Map<Long, List<CatalogReview>> approvedByProduct() {
        Map<Long, List<CatalogReview>> out = new HashMap<>();
        try {
            jdbc.query("SELECT product_id, customer_name, rating, comment, created_at FROM store_review "
                    + "WHERE status = 'APPROVED' ORDER BY created_at DESC, id DESC", rs -> {
                out.computeIfAbsent(rs.getLong("product_id"), k -> new ArrayList<>()).add(CatalogReview.builder()
                        .name(rs.getString("customer_name"))
                        .rating(rs.getInt("rating"))
                        .comment(rs.getString("comment"))
                        .date(rs.getTimestamp("created_at").toLocalDateTime().toLocalDate().toString())
                        .build());
            });
        } catch (DataAccessException e) {
            log.warn("Tienda: no se pudieron leer las reseñas ({}). ¿Falta correr el SQL de store_review?", e.getMostSpecificCause().getMessage());
        }
        return out;
    }

    @Transactional(readOnly = true)
    public List<ReviewRow> reviews(String status) throws BusinessException {
        guard.assertCanView();
        boolean all = status == null || status.isBlank();
        return jdbc.query("SELECT r.*, p.name AS product_name FROM store_review r LEFT JOIN product p ON p.id = r.product_id "
                        + (all ? "" : "WHERE r.status = :status ") + "ORDER BY r.created_at DESC, r.id DESC LIMIT 300",
                new MapSqlParameterSource("status", status),
                (rs, i) -> ReviewRow.builder()
                        .id(rs.getLong("id"))
                        .productId(rs.getLong("product_id"))
                        .productName(rs.getString("product_name"))
                        .orderNumber(rs.getString("store_order_id"))
                        .customerName(rs.getString("customer_name"))
                        .rating(rs.getInt("rating"))
                        .comment(rs.getString("comment"))
                        .status(rs.getString("status"))
                        .date(rs.getTimestamp("created_at").toLocalDateTime().format(MINUTE))
                        .build());
    }

    @Transactional(rollbackFor = Exception.class)
    public void setReviewStatus(long id, String status) throws BusinessException {
        guard.assertCanEdit();
        int changed = jdbc.update("UPDATE store_review SET status = :status, reviewed_at = :now, reviewed_by = :user WHERE id = :id",
                new MapSqlParameterSource("status", status).addValue("id", id)
                        .addValue("now", Timestamp.valueOf(GuatemalaDateTime.now()))
                        .addValue("user", guard.currentUserId()));
        if (changed == 0) {
            throw new BusinessException("Esa reseña ya no existe.");
        }
    }

    // ─── Carritos sin pagar ─────────────────────────────────────────

    /** La tienda avisa de un pedido que llegó al pago y no se pagó. Repetir el aviso no hace nada. */
    @Transactional(rollbackFor = Exception.class)
    public void saveAbandoned(AbandonedRequest r) {
        jdbc.update("INSERT INTO store_abandoned (store_order_id, ordered_at, customer_name, phone, email, total, pay_url, items, created_at) "
                        + "VALUES (:order, :date, :name, :phone, :email, :total, :url, :items, :now) ON CONFLICT DO NOTHING",
                new MapSqlParameterSource("order", r.getStoreOrderId().trim())
                        .addValue("date", timestamp(r.getCreatedAt()), java.sql.Types.TIMESTAMP)
                        .addValue("name", r.getCustomerName().trim())
                        .addValue("phone", r.getPhone().trim())
                        .addValue("email", r.getEmail() == null || r.getEmail().isBlank() ? null : r.getEmail().trim())
                        .addValue("total", r.getTotal())
                        .addValue("url", r.getPayUrl())
                        .addValue("items", json(r.getItems() == null ? List.of() : r.getItems()))
                        .addValue("now", Timestamp.valueOf(GuatemalaDateTime.now())));
    }

    /** Carritos sin pagar de los últimos 30 días. Los que al final sí se pagaron ya no salen. */
    @Transactional(readOnly = true)
    public List<AbandonedRow> abandoned() throws BusinessException {
        guard.assertCanView();
        return jdbc.query("SELECT a.* FROM store_abandoned a WHERE a.created_at >= :since "
                        + "AND NOT EXISTS (SELECT 1 FROM store_order o WHERE o.store_order_id = a.store_order_id) "
                        + "ORDER BY CASE WHEN a.contacted_at IS NULL THEN 0 ELSE 1 END, a.ordered_at DESC NULLS LAST, a.id DESC LIMIT 300",
                new MapSqlParameterSource("since", Timestamp.valueOf(GuatemalaDateTime.now().minusDays(ABANDONED_DAYS))),
                (rs, i) -> AbandonedRow.builder()
                        .id(rs.getLong("id"))
                        .orderNumber(rs.getString("store_order_id"))
                        .date(rs.getTimestamp("ordered_at") == null ? null : rs.getTimestamp("ordered_at").toLocalDateTime().format(MINUTE))
                        .customerName(rs.getString("customer_name"))
                        .phone(rs.getString("phone"))
                        .email(rs.getString("email"))
                        .total(rs.getBigDecimal("total"))
                        .payUrl(rs.getString("pay_url"))
                        .contactedAt(rs.getTimestamp("contacted_at") == null ? null
                                : rs.getTimestamp("contacted_at").toLocalDateTime().format(MINUTE))
                        .items(lines(rs.getString("items")))
                        .build());
    }

    @Transactional(rollbackFor = Exception.class)
    public void setContacted(long id, boolean contacted) throws BusinessException {
        guard.assertCanEdit();
        jdbc.update("UPDATE store_abandoned SET contacted_at = :at, contacted_by = :user WHERE id = :id",
                new MapSqlParameterSource("id", id)
                        .addValue("at", contacted ? Timestamp.valueOf(GuatemalaDateTime.now()) : null, java.sql.Types.TIMESTAMP)
                        .addValue("user", contacted ? guard.currentUserId() : null, java.sql.Types.BIGINT));
    }

    /** Manda al cliente la plantilla de «dejaste tu pedido sin terminar» y lo deja marcado como escrito. */
    @Transactional(rollbackFor = Exception.class)
    public void sendReminder(long id) throws BusinessException {
        guard.assertCanEdit();
        List<java.util.Map<String, Object>> rows = jdbc.queryForList(
                "SELECT customer_name, phone, pay_url, items FROM store_abandoned WHERE id = :id", new MapSqlParameterSource("id", id));
        if (rows.isEmpty()) {
            throw new BusinessException("Ese pedido sin terminar ya no existe.");
        }
        String notReady = templates.notReady("UNPAID");
        if (notReady != null) {
            throw new BusinessException(notReady);
        }
        java.util.Map<String, Object> row = new org.springframework.util.LinkedCaseInsensitiveMap<>();
        row.putAll(rows.get(0));
        String products = lines((String) row.get("items")).stream().map(OrderLine::getName)
                .filter(n -> n != null && !n.isBlank()).map(String::trim).limit(3)
                .collect(java.util.stream.Collectors.joining(", "));
        String problem;
        try {
            problem = notifier.unpaidReminder(id, (String) row.get("customer_name"), (String) row.get("phone"), products,
                    (String) row.get("pay_url"));
        } catch (Exception e) {
            log.warn("Tienda: no se pudo poner en cola el recordatorio de pedido sin terminar: {}", e.getMessage());
            throw new BusinessException("No se pudo enviar el mensaje. Intenta de nuevo.");
        }
        if (problem != null) {
            throw new BusinessException(problem);
        }
        jdbc.update("UPDATE store_abandoned SET contacted_at = :at, contacted_by = :user WHERE id = :id",
                new MapSqlParameterSource("id", id).addValue("at", Timestamp.valueOf(GuatemalaDateTime.now()))
                        .addValue("user", guard.currentUserId(), java.sql.Types.BIGINT));
    }

    private static Timestamp timestamp(String value) {
        try {
            return value == null || value.isBlank() ? null : Timestamp.valueOf(LocalDateTime.parse(value.trim()));
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private String json(List<OrderLine> items) {
        try {
            return mapper.writeValueAsString(items);
        } catch (JsonProcessingException e) {
            return "[]";
        }
    }

    private List<OrderLine> lines(String json) {
        try {
            return json == null || json.isBlank() ? List.of() : mapper.readValue(json, LINES);
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }
}
