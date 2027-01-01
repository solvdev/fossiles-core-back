package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.exception.ResourceNotFoundException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.LocationEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.PermissionEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.RoleEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.UserEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.UserRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.ProductInventorySizesJson;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Inventarios › Salidas especiales: producto que sale de Bodega PT o de Devoluciones sin ser envío ni venta (lo
 * tomó gerencia, regalo, muestra, fotos, dañado u otro caso). La salida descarga la existencia en el momento y
 * deja su propio movimiento de kardex, no un ajuste. Lo que regresa (muestras, fotos) se reingresa a la misma
 * bodega desde la misma salida.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(rollbackFor = Exception.class)
public class SpecialOutflowService {

    public static final String PERM_VIEW = "INVENTARIOS.SALIDAS_ESPECIALES.VER";
    public static final String PERM_CREATE = "INVENTARIOS.SALIDAS_ESPECIALES.CREAR";

    public static final String REFERENCE_TYPE = "SPECIAL_OUTFLOW";
    public static final String MOVEMENT_OUT = "SPECIAL_OUTFLOW";
    public static final String MOVEMENT_RETURN = "SPECIAL_OUTFLOW_RETURN";

    public static final String WAREHOUSE_PT = "PT";
    public static final String WAREHOUSE_RETURNS = "DEV";

    /** Quien registra desde la app de bodega (dispositivo dedicado, sin usuario). */
    private static final String APP_LABEL = "App bodega";

    /** Motivos fijos. {@code returnable}: la pieza puede regresar a bodega; {@code noteRequired}: exige nota. */
    public record Reason(String code, String label, boolean returnable, boolean noteRequired) {
    }

    public static final List<Reason> REASONS = List.of(
            new Reason("GERENCIA", "Lo tomó gerencia", false, false),
            new Reason("REGALO", "Regalo o cortesía", false, false),
            new Reason("MUESTRA", "Muestra para cliente o vendedor", true, false),
            new Reason("FOTOS", "Fotos o exhibición", true, false),
            new Reason("DANADO", "Dañado o baja", false, false),
            new Reason("OTRO", "Otro", true, true));

    private final JdbcTemplate jdbc;
    private final ProductInventoryService productInventoryService;
    private final SecurityUtil securityUtil;
    private final UserRepository userRepository;

    // ───────────────────────── datos ─────────────────────────

    public record CreateRequest(String warehouse, Long productId, Long colorId, String sizeLabel, BigDecimal quantity,
                                String reason, String takenBy, String note, Boolean returnable) {
    }

    public record ReturnRequest(BigDecimal quantity, String note) {
    }

    public record Outflow(Long id, String number, LocalDateTime date, String warehouse, String warehouseName,
                          Long productId, String productCode, String productName, Long colorId, String colorName,
                          String sizeLabel, BigDecimal quantity, BigDecimal returnedQuantity, String reason,
                          String reasonLabel, String takenBy, String note, boolean returnable, BigDecimal unitCost,
                          String createdBy) {
    }

    /** Existencia de un producto y color en las dos bodegas; las tallas solo vienen en cinchos. */
    public record StockOption(Long productId, String productCode, String productName, Long colorId, String colorName,
                              BigDecimal ptQuantity, BigDecimal returnsQuantity, Map<String, BigDecimal> ptSizes,
                              Map<String, BigDecimal> returnsSizes) {
    }

    public record Options(List<Reason> reasons, List<StockOption> stock, String ptName, String returnsName,
                          boolean canCreate) {
    }

    public record ListResponse(LocalDate from, LocalDate to, boolean canCreate, List<Reason> reasons,
                               List<Outflow> rows) {
    }

    private record Actor(Long userId, String label) {
    }

    // ───────────────────────── web (con usuario) ─────────────────────────

    @Transactional(readOnly = true)
    public ListResponse list(LocalDate from, LocalDate to) throws BusinessException {
        UserEntity user = currentUser();
        if (!(canCreate(user) || isAdmin(user) || hasPermission(user, PERM_VIEW))) {
            throw new BusinessException("No tiene permiso para ver las salidas especiales.");
        }
        LocalDate end = to != null ? to : LocalDate.now();
        LocalDate start = from != null ? from : end.withDayOfMonth(1);
        if (start.isAfter(end)) {
            throw new BusinessException("La fecha inicial no puede ser mayor que la final.");
        }
        return new ListResponse(start, end, canCreate(user), REASONS, query(
                "WHERE o.outflow_date >= ? AND o.outflow_date < ? ORDER BY o.outflow_date DESC, o.id DESC",
                Timestamp.valueOf(start.atStartOfDay()), Timestamp.valueOf(end.plusDays(1).atStartOfDay())));
    }

    @Transactional(readOnly = true)
    public Options options() throws BusinessException {
        UserEntity user = currentUser();
        if (!canCreate(user)) {
            throw new BusinessException("No tiene permiso para registrar salidas especiales.");
        }
        return buildOptions(true);
    }

    public Outflow create(CreateRequest request) throws BusinessException {
        return register(request, webActor());
    }

    public Outflow registerReturn(Long outflowId, ReturnRequest request) throws BusinessException {
        return applyReturn(outflowId, request, webActor());
    }

    // ───────────────────────── app de bodega (sin usuario) ─────────────────────────

    @Transactional(readOnly = true)
    public Options optionsForApp() throws BusinessException {
        return buildOptions(true);
    }

    /** Últimas salidas y las que siguen pendientes de regresar, para la pantalla de la app. */
    @Transactional(readOnly = true)
    public List<Outflow> recentForApp() {
        return query("WHERE o.outflow_date >= ? OR (o.returnable AND o.returned_quantity < o.quantity) "
                        + "ORDER BY o.outflow_date DESC, o.id DESC LIMIT 60",
                Timestamp.valueOf(LocalDate.now().minusDays(2).atStartOfDay()));
    }

    public Outflow createFromApp(CreateRequest request) throws BusinessException {
        return register(request, appActor());
    }

    public Outflow registerReturnFromApp(Long outflowId, ReturnRequest request) throws BusinessException {
        return applyReturn(outflowId, request, appActor());
    }

    // ───────────────────────── registrar ─────────────────────────

    private Outflow register(CreateRequest request, Actor actor) throws BusinessException {
        if (request == null || request.productId() == null) {
            throw new BusinessException("Elija el producto de la salida.");
        }
        LocationEntity location = warehouseLocation(request.warehouse());
        Reason reason = reasonOf(request.reason());
        BigDecimal quantity = wholeQuantity(request.quantity());
        String takenBy = clean(request.takenBy(), 120);
        if (takenBy == null) {
            throw new BusinessException("Escriba quién tomó la pieza.");
        }
        String note = clean(request.note(), 500);
        if (reason.noteRequired() && note == null) {
            throw new BusinessException("Con el motivo «" + reason.label() + "» la nota es obligatoria.");
        }
        boolean returnable = reason.returnable() && Boolean.TRUE.equals(request.returnable());

        Long productId = request.productId();
        Long colorId = request.colorId();
        String size = ProductInventorySizesJson.normalizeKey(request.sizeLabel());
        if (productInventoryService.tracksStockBySize(productId)) {
            if (size.isEmpty()) {
                throw new BusinessException("Este producto se controla por talla: elija la talla que sale.");
            }
        } else {
            size = "";
        }
        BigDecimal available = productInventoryService.getAvailableQuantity(productId, location.getId(), colorId, size);
        if (quantity.compareTo(available) > 0) {
            throw new BusinessException("En " + location.getName() + " solo hay " + plain(available)
                    + " de ese producto" + (size.isEmpty() ? "" : " en talla " + size) + ".");
        }

        Long id = jdbc.queryForObject("""
                INSERT INTO special_outflow (outflow_number, outflow_date, location_id, product_id, color_id,
                                             size_label, quantity, reason, taken_by, note, returnable, unit_cost,
                                             created_by, created_by_label)
                VALUES ('SAL-' || lpad(nextval('special_outflow_number_seq')::text, 5, '0'), ?, ?, ?, ?, ?, ?, ?, ?, ?,
                        ?, ?, ?, ?)
                RETURNING id
                """, Long.class, Timestamp.valueOf(LocalDateTime.now()), location.getId(), productId, colorId,
                size.isEmpty() ? null : size, quantity, reason.code(), takenBy, note, returnable,
                unitCost(productId, colorId), actor.userId(), actor.label());
        String number = jdbc.queryForObject("SELECT outflow_number FROM special_outflow WHERE id = ?", String.class, id);

        String description = "Salida especial " + number + " · " + reason.label() + " · la tomó " + takenBy
                + (note == null ? "" : " · " + note);
        try {
            productInventoryService.decrementInventory(productId, location.getId(), colorId, quantity,
                    REFERENCE_TYPE, id, number, truncate(description, 500), size.isEmpty() ? null : size,
                    MOVEMENT_OUT, null);
        } catch (ResourceNotFoundException e) {
            throw new BusinessException("No hay existencia de ese producto en " + location.getName() + ".");
        }
        log.info("Salida especial {}: producto {} color {} x{} de {} ({})", number, productId, colorId, quantity,
                location.getName(), reason.code());
        return findById(id);
    }

    private Outflow applyReturn(Long outflowId, ReturnRequest request, Actor actor) throws BusinessException {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM special_outflow WHERE id = ? FOR UPDATE", outflowId);
        if (rows.isEmpty()) {
            throw new BusinessException("No existe esa salida especial.");
        }
        Map<String, Object> row = rows.get(0);
        if (!Boolean.TRUE.equals(row.get("returnable"))) {
            throw new BusinessException("Esa salida es definitiva: no se marcó para regresar a bodega.");
        }
        BigDecimal quantity = wholeQuantity(request == null ? null : request.quantity());
        BigDecimal pending = ((BigDecimal) row.get("quantity")).subtract((BigDecimal) row.get("returned_quantity"));
        if (quantity.compareTo(pending) > 0) {
            throw new BusinessException("Solo quedan " + plain(pending) + " pendientes de regresar en esa salida.");
        }
        String number = (String) row.get("outflow_number");
        String note = clean(request.note(), 500);
        Long colorId = row.get("color_id") == null ? null : ((Number) row.get("color_id")).longValue();

        jdbc.update("INSERT INTO special_outflow_return (outflow_id, quantity, note, created_by, created_by_label) "
                + "VALUES (?, ?, ?, ?, ?)", outflowId, quantity, note, actor.userId(), actor.label());
        jdbc.update("UPDATE special_outflow SET returned_quantity = returned_quantity + ? WHERE id = ?",
                quantity, outflowId);
        productInventoryService.creditWithMovement(((Number) row.get("product_id")).longValue(),
                ((Number) row.get("location_id")).longValue(), colorId, quantity, (String) row.get("size_label"),
                MOVEMENT_RETURN, REFERENCE_TYPE, outflowId, number,
                truncate("Regresó de la salida especial " + number + (note == null ? "" : " · " + note), 500));
        return findById(outflowId);
    }

    // ───────────────────────── consultas ─────────────────────────

    private Options buildOptions(boolean canCreate) throws BusinessException {
        LocationEntity pt = warehouseLocation(WAREHOUSE_PT);
        LocationEntity returns = warehouseLocation(WAREHOUSE_RETURNS);
        List<StockOption> stock = new ArrayList<>();
        jdbc.query("""
                SELECT p.id AS product_id, p.code, p.name, pil.color_id, c.name AS color_name,
                       COALESCE(MAX(pil.quantity) FILTER (WHERE pil.location_id = ?), 0) AS pt_qty,
                       COALESCE(MAX(pil.quantity) FILTER (WHERE pil.location_id = ?), 0) AS dev_qty,
                       MAX(pil.sizes_data) FILTER (WHERE pil.location_id = ?) AS pt_sizes,
                       MAX(pil.sizes_data) FILTER (WHERE pil.location_id = ?) AS dev_sizes
                FROM product_inventory_location pil
                JOIN product p ON p.id = pil.product_id
                LEFT JOIN colors c ON c.id = pil.color_id
                WHERE pil.location_id IN (?, ?) AND pil.quantity > 0
                GROUP BY p.id, p.code, p.name, pil.color_id, c.name
                ORDER BY p.code, c.name
                """, rs -> {
            Long productId = rs.getLong("product_id");
            Map<String, BigDecimal> ptSizes = Map.of();
            Map<String, BigDecimal> devSizes = Map.of();
            String ptRaw = rs.getString("pt_sizes");
            String devRaw = rs.getString("dev_sizes");
            if ((ProductInventorySizesJson.hasNonEmptyBreakdown(ptRaw)
                    || ProductInventorySizesJson.hasNonEmptyBreakdown(devRaw))
                    && productInventoryService.tracksStockBySize(productId)) {
                ptSizes = positive(ProductInventorySizesJson.parse(ptRaw));
                devSizes = positive(ProductInventorySizesJson.parse(devRaw));
            }
            long color = rs.getLong("color_id");
            stock.add(new StockOption(productId, rs.getString("code"), rs.getString("name"),
                    rs.wasNull() ? null : color, rs.getString("color_name"), rs.getBigDecimal("pt_qty"),
                    rs.getBigDecimal("dev_qty"), ptSizes, devSizes));
        }, pt.getId(), returns.getId(), pt.getId(), returns.getId(), pt.getId(), returns.getId());
        return new Options(REASONS, stock, pt.getName(), returns.getName(), canCreate);
    }

    private Outflow findById(Long id) throws BusinessException {
        List<Outflow> found = query("WHERE o.id = ?", id);
        if (found.isEmpty()) {
            throw new BusinessException("No existe esa salida especial.");
        }
        return found.get(0);
    }

    private List<Outflow> query(String where, Object... args) {
        Long ptId = ptLocationIdOrNull();
        return jdbc.query("""
                SELECT o.*, p.code AS product_code, p.name AS product_name, c.name AS color_name,
                       l.name AS location_name,
                       COALESCE(NULLIF(TRIM(COALESCE(u.first_name, '') || ' ' || COALESCE(u.last_name, '')), ''),
                                u.username, o.created_by_label) AS created_by_name
                FROM special_outflow o
                JOIN product p ON p.id = o.product_id
                LEFT JOIN colors c ON c.id = o.color_id
                LEFT JOIN locations l ON l.id = o.location_id
                LEFT JOIN users u ON u.id = o.created_by
                """ + where, (rs, i) -> {
            long locationId = rs.getLong("location_id");
            long color = rs.getLong("color_id");
            Long colorId = rs.wasNull() ? null : color;
            String code = rs.getString("reason");
            return new Outflow(rs.getLong("id"), rs.getString("outflow_number"),
                    rs.getTimestamp("outflow_date").toLocalDateTime(),
                    ptId != null && ptId == locationId ? WAREHOUSE_PT : WAREHOUSE_RETURNS,
                    rs.getString("location_name"), rs.getLong("product_id"), rs.getString("product_code"),
                    rs.getString("product_name"), colorId, rs.getString("color_name"), rs.getString("size_label"),
                    rs.getBigDecimal("quantity"), rs.getBigDecimal("returned_quantity"), code, reasonLabel(code),
                    rs.getString("taken_by"), rs.getString("note"), rs.getBoolean("returnable"),
                    rs.getBigDecimal("unit_cost"), rs.getString("created_by_name"));
        }, args);
    }

    /** Costo unitario vigente del costeo de productos (por color, o el general); null si aún no se ha costeado. */
    private BigDecimal unitCost(Long productId, Long colorId) {
        try {
            List<BigDecimal> found = jdbc.query("""
                    SELECT COALESCE(pcc.total_cost, pcd.total_cost) AS unit_cost
                    FROM (SELECT id FROM product_cost_version
                          ORDER BY (effective_from <= CURRENT_DATE) DESC, effective_from DESC, id DESC LIMIT 1) v
                    LEFT JOIN product_cost pcd ON pcd.version_id = v.id AND pcd.product_id = ? AND pcd.color_id IS NULL
                    LEFT JOIN product_cost pcc ON pcc.version_id = v.id AND pcc.product_id = ? AND pcc.color_id = ?
                    """, (rs, i) -> rs.getBigDecimal("unit_cost"), productId, productId, colorId);
            BigDecimal cost = found.isEmpty() ? null : found.get(0);
            return cost != null && cost.signum() > 0 ? cost : null;
        } catch (RuntimeException e) {
            log.warn("No se pudo leer el costo del producto {}: {}", productId, e.getMessage());
            return null;
        }
    }

    // ───────────────────────── apoyo ─────────────────────────

    private LocationEntity warehouseLocation(String warehouse) throws BusinessException {
        String key = warehouse == null ? "" : warehouse.trim().toUpperCase(Locale.ROOT);
        if (WAREHOUSE_PT.equals(key)) {
            return productInventoryService
                    .getDispatchSourceWarehouses(ProductInventoryService.DispatchSource.PT_ONLY).get(0);
        }
        if (WAREHOUSE_RETURNS.equals(key)) {
            return productInventoryService
                    .getDispatchSourceWarehouses(ProductInventoryService.DispatchSource.RETURNS_ONLY).get(0);
        }
        throw new BusinessException("Elija de cuál bodega sale: Bodega PT o Devoluciones.");
    }

    private Long ptLocationIdOrNull() {
        try {
            return warehouseLocation(WAREHOUSE_PT).getId();
        } catch (BusinessException e) {
            return null;
        }
    }

    private static Reason reasonOf(String code) throws BusinessException {
        String key = code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
        for (Reason reason : REASONS) {
            if (reason.code().equals(key)) {
                return reason;
            }
        }
        throw new BusinessException("Elija el motivo de la salida.");
    }

    private static String reasonLabel(String code) {
        for (Reason reason : REASONS) {
            if (reason.code().equals(code)) {
                return reason.label();
            }
        }
        return code;
    }

    private static BigDecimal wholeQuantity(BigDecimal quantity) throws BusinessException {
        if (quantity == null || quantity.signum() <= 0 || quantity.stripTrailingZeros().scale() > 0) {
            throw new BusinessException("La cantidad debe ser un número entero mayor que cero.");
        }
        return quantity;
    }

    private static Map<String, BigDecimal> positive(Map<String, BigDecimal> sizes) {
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        sizes.forEach((size, qty) -> {
            if (qty != null && qty.signum() > 0) {
                out.put(size, qty);
            }
        });
        return out;
    }

    private static String clean(String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return truncate(value.trim(), max);
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    // ───────────────────────── permisos ─────────────────────────

    private Actor webActor() throws BusinessException {
        UserEntity user = currentUser();
        if (!canCreate(user)) {
            throw new BusinessException("No tiene permiso para registrar salidas especiales.");
        }
        return new Actor(user.getId(), null);
    }

    /** La app no exige sesión; si la hay (bodega inició sesión para otro módulo), queda quién registró. */
    private Actor appActor() {
        Long userId = null;
        try {
            userId = securityUtil.getCurrentUserId();
        } catch (RuntimeException e) {
            log.debug("Salida especial desde la app sin usuario: {}", e.getMessage());
        }
        return new Actor(userId, APP_LABEL);
    }

    private UserEntity currentUser() throws BusinessException {
        Long userId = securityUtil.getCurrentUserId();
        UserEntity user = userId == null ? null : userRepository.findById(userId).orElse(null);
        if (user == null) {
            throw new BusinessException("No se pudo identificar el usuario autenticado.");
        }
        return user;
    }

    private boolean canCreate(UserEntity user) {
        return isAdmin(user) || hasPermission(user, PERM_CREATE);
    }

    private boolean isAdmin(UserEntity user) {
        if (user.getRoles() == null) {
            return false;
        }
        for (RoleEntity role : user.getRoles()) {
            if (role != null && role.getName() != null
                    && role.getName().toUpperCase(Locale.ROOT).contains("ADMIN")) {
                return true;
            }
        }
        return false;
    }

    private boolean hasPermission(UserEntity user, String code) {
        if (user.getRoles() == null) {
            return false;
        }
        for (RoleEntity role : user.getRoles()) {
            if (role == null || role.getPermissions() == null) {
                continue;
            }
            for (PermissionEntity permission : role.getPermissions()) {
                if (permission != null && code.equals(permission.getCode())) {
                    return true;
                }
            }
        }
        return false;
    }
}
