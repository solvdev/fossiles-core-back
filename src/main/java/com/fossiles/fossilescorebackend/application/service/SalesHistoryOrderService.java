package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.util.ProductCinchoType;
import com.fossiles.fossilescorebackend.application.util.SalesHistoryOrderCalculator;
import com.fossiles.fossilescorebackend.application.util.SalesHistoryOrderCalculator.Input;
import com.fossiles.fossilescorebackend.application.util.SalesHistoryOrderCalculator.Options;
import com.fossiles.fossilescorebackend.application.util.SalesHistoryOrderCalculator.Plan;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ColorEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LocationEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.ProductEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ColorRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.ProductRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import com.fossiles.fossilescorebackend.infrastructure.util.ProductInventorySizesJson;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Orden de producción sugerida a partir del historial de un mes (p. ej. enero 2026 para producir enero 2027):
 * lo que se vendió ese mes, ajustado por el crecimiento esperado, menos lo que ya hay en Bodega PT + Devoluciones,
 * en kioscos y en órdenes de kioscos sin terminar. Solo calcula: la orden se revisa y se guarda en Órdenes de
 * producción.
 */
@Service
@RequiredArgsConstructor
public class SalesHistoryOrderService {

    static final int DEFAULT_RECENT_DAYS = 60;

    private final NamedParameterJdbcTemplate jdbc;
    private final ProductRepository productRepository;
    private final ColorRepository colorRepository;
    private final ProductInventoryService productInventoryService;

    public record Line(Long productId, String productCode, String productName, Long colorId, String colorName,
                       String size, boolean cincho, boolean inactive, int historySold, BigDecimal recentMonthly,
                       int warehouseStock, int kioskStock, int inProduction, int demand, int available,
                       int suggested, String abc, String trend, String basis, List<OrderInProduction> orders) {
    }

    /** Una orden sin terminar que aporta a «en producción» de la línea: de ahí se puede parar. */
    public record OrderInProduction(Long orderId, String code, int pending) {
    }

    public record Suggestion(int periodYear, int periodMonth, boolean hasHistory, String fileName,
                             BigDecimal growthPercent, BigDecimal coverageMonths, int recentDays, boolean useRecentWhenHigher,
                             boolean countKioskStock, int totalHistory, int totalDemand, int totalAvailable,
                             int totalSuggested, List<Line> lines) {
    }

    private static final class Agg {
        final Long productId;
        final Long colorId;
        final String size;
        int history;
        BigDecimal recent = BigDecimal.ZERO;
        int warehouse;
        int kiosks;
        int inProduction;
        final Map<Long, OrderInProduction> orders = new LinkedHashMap<>();

        void addInProduction(Long orderId, String code, int pending) {
            inProduction += pending;
            if (pending > 0) {
                orders.merge(orderId, new OrderInProduction(orderId, code, pending),
                        (a, b) -> new OrderInProduction(orderId, code, a.pending() + b.pending()));
            }
        }

        Agg(Long productId, Long colorId, String size) {
            this.productId = productId;
            this.colorId = colorId;
            this.size = size;
        }
    }

    /** Líneas por producto + color + talla. Si el historial no trae talla, todo ese producto se ve sin talla. */
    private static final class Lines {
        final Map<String, Agg> byKey = new LinkedHashMap<>();
        final Set<String> withoutSize = new HashSet<>();

        Agg get(Long productId, Long colorId, String rawSize) {
            String productColor = productId + "|" + (colorId == null ? "" : colorId);
            String size = withoutSize.contains(productColor)
                    ? ""
                    : ProductInventorySizesJson.normalizeKey(rawSize).toUpperCase();
            return byKey.computeIfAbsent(productColor + "|" + size, k -> new Agg(productId, colorId, size));
        }
    }

    @Transactional(readOnly = true)
    public Suggestion suggest(int year, int month, BigDecimal growthPercent, BigDecimal coverageMonths,
                              Integer recentDays,
                              boolean useRecentWhenHigher, boolean countKioskStock) throws BusinessException {
        BigDecimal growth = growthPercent == null ? BigDecimal.ZERO : growthPercent;
        if (growth.compareTo(new BigDecimal("-90")) < 0 || growth.compareTo(new BigDecimal("500")) > 0) {
            throw new BusinessException("El crecimiento debe estar entre -90% y 500%.");
        }
        int days = recentDays == null || recentDays < 7 ? DEFAULT_RECENT_DAYS : Math.min(recentDays, 365);
        BigDecimal coverage = coverageMonths == null ? BigDecimal.ONE : coverageMonths;
        if (coverage.compareTo(new BigDecimal("0.25")) < 0 || coverage.compareTo(new BigDecimal("6")) > 0) {
            throw new BusinessException("La cobertura debe estar entre 0.25 y 6 meses.");
        }
        Options options = new Options(growth, coverage, useRecentWhenHigher, countKioskStock);

        List<Map<String, Object>> batch = jdbc.queryForList(
                "SELECT id, file_name FROM sales_history_batch WHERE period_year = :y AND period_month = :m",
                new MapSqlParameterSource("y", year).addValue("m", month));
        boolean hasHistory = !batch.isEmpty();
        String fileName = hasHistory ? (String) batch.get(0).get("file_name") : null;

        Lines lines = new Lines();
        if (hasHistory) {
            loadHistory(((Number) batch.get(0).get("id")).longValue(), lines);
        }
        loadRecentSales(GuatemalaDateTime.today().minusDays(days), days, lines);
        loadKioskStock(lines);
        loadWarehouseStock(lines);
        loadInProduction(lines);

        Map<Long, ProductEntity> products = productRepository.findAllById(
                        lines.byKey.values().stream().map(a -> a.productId).collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(ProductEntity::getId, Function.identity()));
        Map<Long, ColorEntity> colors = colorRepository.findAllById(
                        lines.byKey.values().stream().map(a -> a.colorId).filter(Objects::nonNull)
                                .collect(Collectors.toSet()))
                .stream().collect(Collectors.toMap(ColorEntity::getId, Function.identity()));

        List<Agg> kept = new ArrayList<>();
        for (Agg a : lines.byKey.values()) {
            ProductEntity product = products.get(a.productId);
            if (product == null || ProductCinchoType.isPackagingProductCode(product.getCode())) {
                continue;
            }
            // Solo lo que se vendió en el historial o se está vendiendo ahora: existencia sin venta no se produce.
            if (a.history > 0 || a.recent.signum() > 0) {
                kept.add(a);
            }
        }
        // Lo más vendido: por el historial; si aún no hay historial, por la venta reciente.
        String[] abc = SalesHistoryOrderCalculator.abc(kept.stream()
                .map(a -> hasHistory ? a.history : a.recent.intValue()).toList());

        List<Line> out = new ArrayList<>();
        int totalHistory = 0;
        int totalDemand = 0;
        int totalAvailable = 0;
        int totalSuggested = 0;
        for (int i = 0; i < kept.size(); i++) {
            Agg a = kept.get(i);
            ProductEntity product = products.get(a.productId);
            ColorEntity color = a.colorId == null ? null : colors.get(a.colorId);
            Plan plan = SalesHistoryOrderCalculator.plan(
                    new Input(a.history, a.recent, a.warehouse, a.kiosks, a.inProduction), options);
            String status = product.getStatus() == null ? "" : product.getStatus().trim().toUpperCase();
            boolean cincho = !a.size.isEmpty()
                    || (product.getCinchoType() != null && !product.getCinchoType().isBlank());
            out.add(new Line(a.productId, product.getCode(), product.getName(), a.colorId,
                    color == null ? null : color.getName(), a.size, cincho,
                    status.equals("INACTIVE") || status.equals("INACTIVO"),
                    a.history, a.recent, a.warehouse, a.kiosks, a.inProduction,
                    plan.demand(), plan.available(), plan.suggested(), abc[i], plan.trend().name(), plan.basis(),
                    List.copyOf(a.orders.values())));
            totalHistory += a.history;
            totalDemand += plan.demand();
            totalAvailable += plan.available();
            totalSuggested += plan.suggested();
        }
        out.sort(Comparator.comparingInt(Line::suggested).reversed()
                .thenComparing(Comparator.comparingInt(Line::historySold).reversed())
                .thenComparing(l -> Objects.toString(l.productCode(), ""))
                .thenComparing(Line::size));

        return new Suggestion(year, month, hasHistory, fileName, growth, coverage, days, useRecentWhenHigher, countKioskStock,
                totalHistory, totalDemand, totalAvailable, totalSuggested, out);
    }

    private void loadHistory(Long batchId, Lines lines) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT product_id, color_id, size_key, quantity FROM sales_history_line WHERE batch_id = :id",
                new MapSqlParameterSource("id", batchId));
        // Primero se marcan los productos que vienen sin talla, para que su existencia por talla caiga en esa línea.
        for (Map<String, Object> row : rows) {
            String size = Objects.toString(row.get("size_key"), "").trim();
            if (size.isEmpty()) {
                lines.withoutSize.add(((Number) row.get("product_id")).longValue() + "|"
                        + (row.get("color_id") == null ? "" : ((Number) row.get("color_id")).longValue()));
            }
        }
        for (Map<String, Object> row : rows) {
            Agg a = lines.get(((Number) row.get("product_id")).longValue(), nullableLong(row.get("color_id")),
                    Objects.toString(row.get("size_key"), ""));
            a.history += ((Number) row.get("quantity")).intValue();
        }
    }

    /** Venta neta de kioscos (VENTA − ANULACION) de los últimos {@code days} días, llevada a un mes. */
    private void loadRecentSales(LocalDate since, int days, Lines lines) {
        String sql = """
                SELECT ks.product_id, ks.color_id, COALESCE(m.size_key, '') AS size_key,
                       SUM(CASE WHEN m.movement_type = 'VENTA' THEN ABS(m.quantity) ELSE -ABS(m.quantity) END) AS sold
                FROM kiosco_movement m
                JOIN kiosco_stock ks ON ks.id = m.kiosco_stock_id
                WHERE m.movement_type IN ('VENTA', 'ANULACION')
                  AND m.created_at >= :since
                GROUP BY ks.product_id, ks.color_id, COALESCE(m.size_key, '')
                """;
        jdbc.query(sql, new MapSqlParameterSource("since", Timestamp.valueOf(since.atStartOfDay())), rs -> {
            BigDecimal sold = rs.getBigDecimal("sold");
            if (sold == null || sold.signum() <= 0) {
                return;
            }
            Agg a = lines.get(rs.getLong("product_id"), nullableLong(rs.getObject("color_id")),
                    rs.getString("size_key"));
            a.recent = a.recent.add(SalesHistoryOrderCalculator.toMonthly(sold, days));
        });
    }

    private void loadKioskStock(Lines lines) {
        // Por ubicación (no por sitio): un kiosco con más de un sitio activo no duplica su existencia.
        jdbc.query("""
                SELECT product_id, color_id, current_stock, sizes_data
                FROM kiosco_stock
                WHERE location_id IN (SELECT location_id FROM kiosk_site
                                      WHERE status = 'ACTIVE' AND location_id IS NOT NULL)
                """, new MapSqlParameterSource(), rs -> {
            addStock(lines, rs.getLong("product_id"), nullableLong(rs.getObject("color_id")),
                    rs.getString("sizes_data"), rs.getBigDecimal("current_stock"), true);
        });
    }

    private void loadWarehouseStock(Lines lines) throws BusinessException {
        List<Long> warehouseIds = productInventoryService.getDispatchSourceWarehouses().stream()
                .map(LocationEntity::getId).toList();
        if (warehouseIds.isEmpty()) {
            return;
        }
        jdbc.query("""
                SELECT product_id, color_id, quantity, sizes_data
                FROM product_inventory_location
                WHERE location_id IN (:ids)
                """, new MapSqlParameterSource("ids", warehouseIds), rs -> {
            addStock(lines, rs.getLong("product_id"), nullableLong(rs.getObject("color_id")),
                    rs.getString("sizes_data"), rs.getBigDecimal("quantity"), false);
        });
    }

    private static void addStock(Lines lines, Long productId, Long colorId, String sizesJson, BigDecimal total,
                                 boolean kiosk) {
        Map<String, BigDecimal> sizes = ProductInventorySizesJson.parse(sizesJson);
        boolean hasPositiveSizes = sizes.values().stream().anyMatch(v -> v != null && v.signum() > 0);
        if (hasPositiveSizes) {
            for (Map.Entry<String, BigDecimal> e : sizes.entrySet()) {
                int qty = e.getValue() == null ? 0 : e.getValue().intValue();
                if (qty > 0) {
                    add(lines.get(productId, colorId, e.getKey()), qty, kiosk);
                }
            }
        } else {
            int qty = total == null ? 0 : total.intValue();
            if (qty > 0) {
                add(lines.get(productId, colorId, ""), qty, kiosk);
            }
        }
    }

    private static void add(Agg a, int qty, boolean kiosk) {
        if (kiosk) {
            a.kiosks += qty;
        } else {
            a.warehouse += qty;
        }
    }

    /**
     * Lo que falta por entrar a bodega de las órdenes de kioscos sin terminar (OPK y OPC de «KIOSCOS»). Con tallas,
     * lo ya recibido se descuenta en proporción porque la orden guarda el recibido total, no por talla.
     */
    private void loadInProduction(Lines lines) {
        String sql = """
                SELECT o.id AS order_id, o.code, i.product_id, i.color_id, i.quantity, i.warehouse_received_qty,
                       i.sizes_data
                FROM production_order_item i
                JOIN production_order o ON o.id = i.production_order_id
                WHERE o.status IN ('PENDING', 'IN_PROGRESS', 'IN_QA')
                  AND i.product_id IS NOT NULL
                  AND (o.code LIKE 'OPK-%'
                       OR (o.order_type IN ('CINCHOS', 'CINCHOS_FOSSILES')
                           AND UPPER(COALESCE(o.customer_name, '')) LIKE '%KIOSCO%'))
                """;
        jdbc.query(sql, new MapSqlParameterSource(), rs -> {
            Long orderId = rs.getLong("order_id");
            String code = rs.getString("code");
            Long productId = rs.getLong("product_id");
            Long colorId = nullableLong(rs.getObject("color_id"));
            int received = Math.max(0, rs.getInt("warehouse_received_qty"));
            Map<String, BigDecimal> sizes = ProductInventorySizesJson.parse(rs.getString("sizes_data"));
            int sizesTotal = sizes.values().stream().filter(Objects::nonNull).mapToInt(BigDecimal::intValue).sum();
            if (sizesTotal > 0) {
                int pendingTotal = Math.max(0, sizesTotal - received);
                for (Map.Entry<String, BigDecimal> e : sizes.entrySet()) {
                    int qty = e.getValue() == null ? 0 : e.getValue().intValue();
                    if (qty > 0) {
                        lines.get(productId, colorId, e.getKey()).addInProduction(orderId, code,
                                (int) Math.round(qty * (double) pendingTotal / sizesTotal));
                    }
                }
            } else {
                int pending = Math.max(0, rs.getInt("quantity") - received);
                if (pending > 0) {
                    lines.get(productId, colorId, "").addInProduction(orderId, code, pending);
                }
            }
        });
    }

    private static Long nullableLong(Object value) {
        return value == null ? null : ((Number) value).longValue();
    }
}
