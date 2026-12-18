package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.response.KioscoPhysicalCountReportResponse;
import com.fossiles.fossilescorebackend.application.dto.response.KioscoPhysicalCountReportResponse.KioscoPhysicalCountRow;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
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
 * Contabilidad > Descuentos: lo que se le descuenta a cada empleado (encargadas de kiosco y cualquier otro) en una
 * quincena, con el formato del «Reporte de Descuentos en Kioscos».
 * <p>
 * Los descuentos se escriben <b>a mano</b> (tabla {@code kiosk_discount}): por los cruces de mercadería (faltante de un
 * color que se compensa con sobrante de otro) el sistema no puede decidirlos. Como en la hoja de contabilidad:
 * faltante = unidades positivas, sobrante = negativas; Total = unidades × precio, o un monto directo sin unidades.
 * <p>
 * Aparte, {@link #getReference} enseña las diferencias de los conteos cerrados en la quincena, solo como consulta.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KioskCountDiscountService {

    /** Conteos sin cerrar que se avisan: los que terminaron hasta este número de días antes de la quincena. */
    private static final int PENDING_LOOKBACK_DAYS = 45;

    /** Cargos que se eligen en el descuento (lista fija de contabilidad, no el puesto de la ficha). */
    public static final List<String> ROLES = List.of("Vendedora", "Suplente", "Facturación", "Venta en Línea",
            "Control de Calidad", "Supervisoras", "Operaciones", "Contabilidad", "Recepción", "Bodega de Despacho");

    private final JdbcTemplate jdbc;
    private final EmployeeDiscountAccessGuard guard;
    private final KioscoInventoryCountService countService;

    // ───────────────────────── registro manual ─────────────────────────

    public record DiscountRequest(Integer chargeYear, Integer chargeMonth, Integer chargeHalf, Long locationId,
                                  String kioskName, String role, Long employeeId, String personName, String concept,
                                  String description, BigDecimal units, BigDecimal unitPrice, BigDecimal total,
                                  String observations, Long countId) {
    }

    public record DiscountEntry(Long id, int chargeYear, int chargeMonth, int chargeHalf, Long locationId,
                                String kioskName, String role, Long employeeId, String personName, String concept,
                                String description,
                                BigDecimal units, BigDecimal unitPrice, BigDecimal total, String observations,
                                Long countId, String createdBy, LocalDateTime createdAt, String updatedBy,
                                LocalDateTime updatedAt) {
    }

    public record DiscountListResponse(int year, int month, int half, boolean canEdit, String preparedBy,
                                       List<DiscountEntry> rows, List<KioskOption> kiosks, List<StaffOption> staff,
                                       List<ProductOption> products) {
    }

    public record KioskOption(Long locationId, String name, String encargada) {
    }

    /** Empleado activo: el puesto y el área solo ayudan a encontrarlo; el cargo del descuento se elige aparte. */
    public record StaffOption(Long id, String name, String position, String department, Long kioskLocationId) {
    }

    public record ProductOption(Long id, String code, String name, BigDecimal price) {
    }

    public DiscountListResponse list(Integer year, Integer month, Integer half) throws BusinessException {
        guard.assertCanView();
        validateQuincena(year, month, half);
        boolean canEdit = guard.canEdit();

        List<DiscountEntry> rows = jdbc.query("SELECT d.*, cu.first_name AS cf, cu.last_name AS cl, cu.username AS cun, "
                        + "uu.first_name AS uf, uu.last_name AS ul, uu.username AS uun "
                        + "FROM kiosk_discount d "
                        + "LEFT JOIN users cu ON cu.id = d.created_by "
                        + "LEFT JOIN users uu ON uu.id = d.updated_by "
                        + "WHERE d.charge_year = ? AND d.charge_month = ? AND d.charge_half = ? ORDER BY d.id",
                (rs, i) -> toEntry(rs), year, month, half);

        List<KioskOption> kiosks = jdbc.query("SELECT l.id, l.name, u.first_name, u.last_name, u.username "
                        + "FROM locations l LEFT JOIN kiosk_site s ON s.location_id = l.id "
                        + "LEFT JOIN users u ON u.id = l.encargado_id "
                        + "WHERE l.categoria = 'KIOSKO' AND COALESCE(s.status, 'ACTIVE') = 'ACTIVE' "
                        + "AND COALESCE(l.pos_test_mode, FALSE) = FALSE AND l.name NOT ILIKE '%DEMOSTRACI%' "
                        + "ORDER BY l.name",
                (rs, i) -> new KioskOption(rs.getLong("id"), rs.getString("name"),
                        fullName(rs.getString("first_name"), rs.getString("last_name"), rs.getString("username"))));

        List<StaffOption> staff = jdbc.query("SELECT e.id, TRIM(CONCAT(e.first_name, ' ', e.last_name)) AS name, "
                        + "e.position, d.name AS department, e.kiosk_location_id "
                        + "FROM employee e LEFT JOIN department d ON d.id = e.department_id "
                        + "WHERE e.status = 'active' ORDER BY 2",
                (rs, i) -> {
                    long kiosk = rs.getLong("kiosk_location_id");
                    return new StaffOption(rs.getLong("id"), rs.getString("name"), rs.getString("position"),
                            rs.getString("department"), rs.wasNull() ? null : kiosk);
                });

        List<ProductOption> products = jdbc.query("SELECT id, code, name, sale_price FROM product ORDER BY name",
                (rs, i) -> new ProductOption(rs.getLong("id"), rs.getString("code"), rs.getString("name"),
                        rs.getBigDecimal("sale_price")));

        return new DiscountListResponse(year, month, half, canEdit, currentUserName(), rows, kiosks, staff, products);
    }

    @Transactional
    public DiscountListResponse create(DiscountRequest request) throws BusinessException {
        Long userId = guard.assertCanEdit();
        Clean c = clean(request);
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO kiosk_discount (charge_year, charge_month, "
                    + "charge_half, location_id, kiosk_name, role, person_name, concept, description, units, "
                    + "unit_price, total, observations, count_id, employee_id, created_by, created_at) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW())", Statement.RETURN_GENERATED_KEYS);
            bind(ps, c);
            ps.setLong(16, userId);
            return ps;
        }, keys);
        return list(c.year, c.month, c.half);
    }

    @Transactional
    public DiscountListResponse update(Long id, DiscountRequest request) throws BusinessException {
        Long userId = guard.assertCanEdit();
        assertExists(id);
        Clean c = clean(request);
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("UPDATE kiosk_discount SET charge_year = ?, charge_month = ?, "
                    + "charge_half = ?, location_id = ?, kiosk_name = ?, role = ?, person_name = ?, concept = ?, "
                    + "description = ?, units = ?, unit_price = ?, total = ?, observations = ?, count_id = ?, "
                    + "employee_id = ?, updated_by = ?, updated_at = NOW() WHERE id = ?");
            bind(ps, c);
            ps.setLong(16, userId);
            ps.setLong(17, id);
            return ps;
        });
        return list(c.year, c.month, c.half);
    }

    @Transactional
    public DiscountListResponse delete(Long id) throws BusinessException {
        guard.assertCanEdit();
        List<int[]> quincena = jdbc.query("SELECT charge_year, charge_month, charge_half FROM kiosk_discount WHERE id = ?",
                (rs, i) -> new int[]{rs.getInt(1), rs.getInt(2), rs.getInt(3)}, id);
        if (quincena.isEmpty()) {
            throw new BusinessException("El descuento ya no existe.");
        }
        jdbc.update("DELETE FROM kiosk_discount WHERE id = ?", id);
        int[] q = quincena.get(0);
        return list(q[0], q[1], q[2]);
    }

    private record Clean(int year, int month, int half, Long locationId, String kioskName, String role,
                         String personName, String concept, String description, BigDecimal units,
                         BigDecimal unitPrice, BigDecimal total, String observations, Long countId,
                         Long employeeId) {
    }

    private Clean clean(DiscountRequest r) throws BusinessException {
        if (r == null) {
            throw new BusinessException("Faltan los datos del descuento.");
        }
        validateQuincena(r.chargeYear(), r.chargeMonth(), r.chargeHalf());
        String kiosk = blankToNull(r.kioskName());
        if (kiosk == null && r.locationId() != null) {
            List<String> names = jdbc.queryForList("SELECT name FROM locations WHERE id = ?", String.class, r.locationId());
            kiosk = names.isEmpty() ? null : names.get(0);
        }
        if (kiosk == null) {
            throw new BusinessException("Indica el kiosco o área.");
        }
        String role = ROLES.stream().filter(x -> x.equalsIgnoreCase(nz(r.role()).trim())).findFirst().orElse(null);
        if (role == null) {
            throw new BusinessException("Elige el cargo de la lista: " + String.join(", ", ROLES) + ".");
        }
        String person = blankToNull(r.personName());
        if (person == null) {
            throw new BusinessException("Indica a quién se le descuenta (nombre).");
        }
        String concept = blankToNull(r.concept());
        if (concept == null) {
            throw new BusinessException("Indica el concepto del descuento.");
        }
        BigDecimal units = r.units();
        BigDecimal price = r.unitPrice();
        BigDecimal total;
        if (units != null && price != null) {
            if (price.signum() < 0) {
                throw new BusinessException("El precio unitario no puede ser negativo (para un sobrante, pon las unidades en negativo).");
            }
            total = units.multiply(price);
        } else {
            total = r.total();
        }
        if (total == null) {
            throw new BusinessException("Pon unidades y precio, o escribe el total del descuento.");
        }
        total = total.setScale(2, RoundingMode.HALF_UP);
        if (total.signum() == 0) {
            throw new BusinessException("El total del descuento no puede ser Q 0.00.");
        }
        return new Clean(r.chargeYear(), r.chargeMonth(), r.chargeHalf(), r.locationId(), limit(kiosk, 120),
                role, limit(person, 150), limit(concept, 200),
                limit(blankToNull(r.description()), 300), units, price, total, blankToNull(r.observations()),
                r.countId(), r.employeeId());
    }

    private static void bind(PreparedStatement ps, Clean c) throws SQLException {
        ps.setInt(1, c.year());
        ps.setInt(2, c.month());
        ps.setInt(3, c.half());
        setLong(ps, 4, c.locationId());
        ps.setString(5, c.kioskName());
        ps.setString(6, c.role());
        ps.setString(7, c.personName());
        ps.setString(8, c.concept());
        ps.setString(9, c.description());
        ps.setBigDecimal(10, c.units());
        ps.setBigDecimal(11, c.unitPrice());
        ps.setBigDecimal(12, c.total());
        ps.setString(13, c.observations());
        setLong(ps, 14, c.countId());
        setLong(ps, 15, c.employeeId());
    }

    private static void setLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    private void assertExists(Long id) throws BusinessException {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM kiosk_discount WHERE id = ?", Integer.class, id);
        if (n == null || n == 0) {
            throw new BusinessException("El descuento ya no existe.");
        }
    }

    private static void validateQuincena(Integer year, Integer month, Integer half) throws BusinessException {
        if (year == null || month == null || half == null || year < 2000 || year > 2100 || month < 1 || month > 12
                || (half != 1 && half != 2)) {
            throw new BusinessException("Indica la quincena de cobro (año, mes y primera o segunda).");
        }
    }

    private static DiscountEntry toEntry(ResultSet rs) throws SQLException {
        long location = rs.getLong("location_id");
        Long locationId = rs.wasNull() ? null : location;
        long count = rs.getLong("count_id");
        Long countId = rs.wasNull() ? null : count;
        long employee = rs.getLong("employee_id");
        Long employeeId = rs.wasNull() ? null : employee;
        return new DiscountEntry(rs.getLong("id"), rs.getInt("charge_year"), rs.getInt("charge_month"),
                rs.getInt("charge_half"), locationId, rs.getString("kiosk_name"), rs.getString("role"),
                employeeId, rs.getString("person_name"), rs.getString("concept"), rs.getString("description"),
                rs.getBigDecimal("units"), rs.getBigDecimal("unit_price"), rs.getBigDecimal("total"),
                rs.getString("observations"), countId,
                fullName(rs.getString("cf"), rs.getString("cl"), rs.getString("cun")),
                toLocalDateTime(rs.getTimestamp("created_at")),
                fullName(rs.getString("uf"), rs.getString("ul"), rs.getString("uun")),
                toLocalDateTime(rs.getTimestamp("updated_at")));
    }

    // ───────────────────────── consulta: diferencias de los conteos ─────────────────────────

    public record ReferenceResponse(LocalDate from, LocalDate to, List<CountInfo> counts, List<PendingCount> pending,
                                    List<DiffRow> rows, List<String> warnings) {
    }

    public record CountInfo(Long countId, Long locationId, String kiosk, String kioskCode, LocalDate periodFrom,
                            LocalDate periodTo, LocalDateTime closedAt, String closedBy, String encargada) {
    }

    public record PendingCount(Long countId, Long locationId, String kiosk, LocalDate periodFrom, LocalDate periodTo,
                               String status) {
    }

    /** Diferencia de un producto en un conteo: faltante positivo, sobrante negativo. Solo consulta. */
    public record DiffRow(String key, Long countId, Long locationId, Long productId, String productCode,
                          String description, boolean packaging, int units, BigDecimal unitPrice, String observation) {
    }

    /** Conteos cerrados entre {@code from} y {@code to} con sus diferencias, para consultar al escribir descuentos. */
    public ReferenceResponse getReference(LocalDate from, LocalDate to) throws BusinessException {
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
        List<CountInfo> diffCounts = new ArrayList<>();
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
                        diffCounts.add(count);
                    }
                }
            }
        }

        Map<Long, BigDecimal> prices = salePrices(diffRows.stream()
                .map(KioscoPhysicalCountRow::getProductId).collect(Collectors.toCollection(LinkedHashSet::new)));
        List<DiffRow> rows = new ArrayList<>();
        for (int i = 0; i < diffRows.size(); i++) {
            KioscoPhysicalCountRow row = diffRows.get(i);
            CountInfo count = diffCounts.get(i);
            String key = count.countId() + ":" + row.getProductId() + ":" + row.getColorId() + ":"
                    + nz(row.getHardwareCondition()) + ":" + nz(row.getSizeLabel());
            rows.add(new DiffRow(key, count.countId(), count.locationId(), row.getProductId(), row.getProductCode(),
                    description(row), row.isPackaging(), -row.getDiferencia(),
                    prices.getOrDefault(row.getProductId(), BigDecimal.ZERO), blankToNull(row.getObservation())));
        }
        return new ReferenceResponse(from, to, counts, pending, rows, warnings);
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

    // ───────────────────────── utilidades ─────────────────────────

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
        return username;
    }

    private static String limit(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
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
