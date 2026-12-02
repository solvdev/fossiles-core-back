package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.response.KioscoPhysicalCountReportResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioscoPhysicalCountReportResponse.KioscoPhysicalCountRow;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * «Reporte de Descuentos en Kioscos»: lo que se le descuenta a la encargada por las diferencias del conteo físico.
 * <p>
 * Entra cada conteo <b>cerrado</b> (liquidado por contabilidad) cuya fecha de cierre cae en la quincena; cada producto
 * con diferencia es una fila. Como en la hoja de contabilidad: faltante = unidades positivas, sobrante = negativas.
 * El precio es el precio de venta del producto. La persona por defecto es la encargada del kiosco
 * ({@code locations.encargado_id}); contabilidad la puede cambiar en pantalla antes de bajar el Excel.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KioskCountDiscountService {

    /** Conteos sin cerrar que se avisan: los que terminaron hasta este número de días antes de la quincena. */
    private static final int PENDING_LOOKBACK_DAYS = 45;

    private final JdbcTemplate jdbc;
    private final KioskCountCalendarAccessGuard guard;
    private final KioscoInventoryCountService countService;

    public record DiscountSheetResponse(LocalDate from, LocalDate to, String preparedBy, List<CountInfo> counts,
                                        List<PendingCount> pending, List<DiscountRow> rows, List<StaffOption> staff,
                                        List<String> warnings) {
    }

    public record CountInfo(Long countId, Long locationId, String kiosk, String kioskCode, LocalDate periodFrom,
                            LocalDate periodTo, LocalDateTime closedAt, String closedBy, String encargada) {
    }

    public record PendingCount(Long countId, Long locationId, String kiosk, LocalDate periodFrom, LocalDate periodTo,
                               String status) {
    }

    /**
     * Una diferencia del conteo. {@code units}: faltante positivo, sobrante negativo. {@code key} es estable entre
     * consultas (conteo + producto + color + herraje + talla) para recordar lo que contabilidad quitó o cambió.
     */
    public record DiscountRow(String key, Long countId, Long locationId, Long productId, String productCode,
                              String description, boolean packaging, int units, BigDecimal unitPrice,
                              String observation) {
    }

    public record StaffOption(String name, String position) {
    }

    public DiscountSheetResponse getSheet(LocalDate from, LocalDate to) throws BusinessException {
        guard.assertCanView();
        if (from == null || to == null) {
            throw new BusinessException("Indica la quincena (desde y hasta).");
        }
        if (to.isBefore(from)) {
            throw new BusinessException("La fecha final no puede ser anterior a la inicial.");
        }
        if (from.plusDays(62).isBefore(to)) {
            throw new BusinessException("El rango no puede pasar de dos meses.");
        }

        List<CountInfo> counts = jdbc.query("SELECT c.id, c.location_id, l.name, l.code, c.period_from, c.period_to, "
                        + "c.closed_at, cu.first_name AS cf, cu.last_name AS cl, cu.username AS cun, "
                        + "eu.first_name AS ef, eu.last_name AS el, eu.username AS eun "
                        + "FROM kiosco_physical_count c "
                        + "JOIN locations l ON l.id = c.location_id "
                        + "LEFT JOIN users cu ON cu.id = c.closed_by "
                        + "LEFT JOIN users eu ON eu.id = l.encargado_id "
                        + "WHERE c.status = 'CERRADO' AND COALESCE(l.pos_test_mode, FALSE) = FALSE "
                        + "AND CAST(c.closed_at AS DATE) BETWEEN ? AND ? "
                        + "ORDER BY l.name, c.period_to, c.id",
                (rs, i) -> new CountInfo(rs.getLong("id"), rs.getLong("location_id"), rs.getString("name"),
                        rs.getString("code"), toLocalDate(rs.getDate("period_from")),
                        toLocalDate(rs.getDate("period_to")), toLocalDateTime(rs.getTimestamp("closed_at")),
                        fullName(rs.getString("cf"), rs.getString("cl"), rs.getString("cun")),
                        fullName(rs.getString("ef"), rs.getString("el"), rs.getString("eun"))),
                Date.valueOf(from), Date.valueOf(to));

        List<PendingCount> pending = jdbc.query("SELECT c.id, c.location_id, l.name, c.period_from, c.period_to, "
                        + "c.status FROM kiosco_physical_count c JOIN locations l ON l.id = c.location_id "
                        + "WHERE c.status <> 'CERRADO' AND COALESCE(l.pos_test_mode, FALSE) = FALSE "
                        + "AND c.period_to BETWEEN ? AND ? ORDER BY c.period_to, l.name",
                (rs, i) -> new PendingCount(rs.getLong("id"), rs.getLong("location_id"), rs.getString("name"),
                        toLocalDate(rs.getDate("period_from")), toLocalDate(rs.getDate("period_to")),
                        rs.getString("status")),
                Date.valueOf(from.minusDays(PENDING_LOOKBACK_DAYS)), Date.valueOf(to));

        List<String> warnings = new ArrayList<>();
        List<KioscoPhysicalCountRow> diffRows = new ArrayList<>();
        List<Long> diffCountIds = new ArrayList<>();
        List<Long> diffLocationIds = new ArrayList<>();
        for (CountInfo count : counts) {
            KioscoPhysicalCountReportResponse report;
            try {
                report = countService.getReport(count.countId());
            } catch (Exception e) {
                log.warn("KIOSK_DISCOUNT_REPORT_FAILED countId={} error={}", count.countId(), e.getMessage());
                warnings.add("No se pudo leer el conteo #" + count.countId() + " de " + count.kiosk() + ": "
                        + e.getMessage());
                continue;
            }
            if (report.getCategories() == null) {
                continue;
            }
            for (var category : report.getCategories()) {
                if (category.getRows() == null) {
                    continue;
                }
                for (KioscoPhysicalCountRow row : category.getRows()) {
                    if (row.getDiferencia() != 0) {
                        diffRows.add(row);
                        diffCountIds.add(count.countId());
                        diffLocationIds.add(count.locationId());
                    }
                }
            }
        }

        Map<Long, BigDecimal> prices = salePrices(diffRows.stream()
                .map(KioscoPhysicalCountRow::getProductId).collect(Collectors.toCollection(LinkedHashSet::new)));
        List<DiscountRow> rows = new ArrayList<>();
        for (int i = 0; i < diffRows.size(); i++) {
            KioscoPhysicalCountRow row = diffRows.get(i);
            Long countId = diffCountIds.get(i);
            String key = countId + ":" + row.getProductId() + ":" + row.getColorId() + ":"
                    + nz(row.getHardwareCondition()) + ":" + nz(row.getSizeLabel());
            rows.add(new DiscountRow(key, countId, diffLocationIds.get(i), row.getProductId(), row.getProductCode(),
                    description(row), row.isPackaging(), -row.getDiferencia(),
                    prices.getOrDefault(row.getProductId(), BigDecimal.ZERO), blankToNull(row.getObservation())));
        }
        for (Long productId : prices.keySet()) {
            if (prices.get(productId).signum() == 0) {
                rows.stream().filter(r -> productId.equals(r.productId())).findFirst().ifPresent(r ->
                        warnings.add("El producto " + r.productCode() + " no tiene precio de venta: su descuento sale en Q 0.00."));
            }
        }

        List<StaffOption> staff = jdbc.query("SELECT TRIM(CONCAT(first_name, ' ', last_name)) AS name, position "
                        + "FROM employee WHERE status = 'active' AND UPPER(COALESCE(position, '')) LIKE '%KIOSC%' "
                        + "ORDER BY 1",
                (rs, i) -> new StaffOption(rs.getString("name"), rs.getString("position")));

        return new DiscountSheetResponse(from, to, currentUserName(), counts, pending, rows, staff, warnings);
    }

    private Map<Long, BigDecimal> salePrices(Set<Long> productIds) {
        Map<Long, BigDecimal> prices = new HashMap<>();
        if (productIds.isEmpty()) {
            return prices;
        }
        String in = productIds.stream().map(id -> "?").collect(Collectors.joining(","));
        jdbc.query("SELECT id, sale_price FROM product WHERE id IN (" + in + ")", rs -> {
            BigDecimal price = rs.getBigDecimal("sale_price");
            prices.put(rs.getLong("id"), price == null ? BigDecimal.ZERO : price);
        }, productIds.toArray());
        for (Long id : productIds) {
            prices.putIfAbsent(id, BigDecimal.ZERO);
        }
        return prices;
    }

    /** «CINCHO CASUAL FOS-19 · CAFE · talla 32 · herraje viejo», como se ve en el conteo. */
    private static String description(KioscoPhysicalCountRow row) {
        StringBuilder text = new StringBuilder(nz(row.getProductName()).trim());
        if (row.getProductCode() != null && !text.toString().contains(row.getProductCode())) {
            text.append(" (").append(row.getProductCode()).append(")");
        }
        if (row.getColorName() != null && !row.getColorName().isBlank()) {
            text.append(" · ").append(row.getColorName().trim());
        }
        if (row.getSizeLabel() != null && !row.getSizeLabel().isBlank()) {
            text.append(" · talla ").append(row.getSizeLabel().trim());
        }
        if ("VIEJO".equalsIgnoreCase(row.getHardwareCondition())) {
            text.append(" · herraje viejo");
        }
        return text.toString();
    }

    private String currentUserName() throws BusinessException {
        Long userId = guard.currentUserId();
        List<String> names = jdbc.query("SELECT first_name, last_name, username FROM users WHERE id = ?",
                (rs, i) -> fullName(rs.getString("first_name"), rs.getString("last_name"), rs.getString("username")),
                userId);
        return names.isEmpty() ? "" : names.get(0);
    }

    private static String fullName(String first, String last, String username) {
        String name = (nz(first) + " " + nz(last)).trim();
        if (!name.isEmpty()) {
            return name;
        }
        return username == null ? null : username;
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static LocalDate toLocalDate(Date value) {
        return value == null ? null : value.toLocalDate();
    }

    private static LocalDateTime toLocalDateTime(Timestamp value) {
        return value == null ? null : value.toLocalDateTime();
    }
}
