package com.fossiles.fossilescorebackend.application.service.costing;

import com.fossiles.fossilescorebackend.application.dto.response.ProductCostingDtos.CostOfSales;
import com.fossiles.fossilescorebackend.application.dto.response.ProductCostingDtos.CostOfSalesProduct;
import com.fossiles.fossilescorebackend.application.dto.response.ProductCostingDtos.CostOfSalesProductsResponse;
import com.fossiles.fossilescorebackend.application.dto.response.ProductCostingDtos.CostOfSalesResponse;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.application.service.KioskSalesSourceResolver;
import com.fossiles.fossilescorebackend.application.service.KioskSalesSourceResolver.SiteSales;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.KioskPeriodConfigEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.KioskSiteEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioskPeriodConfigRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.KioskSiteRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Costo de lo vendido por kiosco.
 * <p>
 * Días con POS (desde el go-live del kiosco): Σ cantidad × costo unitario de la versión de costos vigente en la
 * fecha de la venta (la de fecha más reciente &lt;= venta; antes de la primera versión, la primera). El color de la
 * línea elige el costo del color si difiere del producto. Los empaques (código SUM*) no tienen costo
 * (decisión del usuario) y cuentan como cubiertos.
 * <p>
 * Lo que no tiene detalle (histórico antes del go-live) o productos sin costo se estiman con el % de costo del
 * producto configurado para el kiosco y el mes (el 18 % de siempre): {@code (ventas − ventas cubiertas) × %}.
 * Sin ninguna versión guardada no hay costo real: todo queda estimado, igual que antes.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KioskCostOfSalesService {

    public static final long MAX_DAYS = 400;

    private final NamedParameterJdbcTemplate jdbc;
    private final KioskSalesSourceResolver salesSourceResolver;
    private final KioskSiteRepository siteRepository;
    private final KioskPeriodConfigRepository configRepository;
    private final ProductCostingAccessGuard guard;

    /** Lo de un día de un kiosco con detalle POS. */
    public record DayCogs(BigDecimal realCost, BigDecimal coveredAmount, BigDecimal units, BigDecimal unitsWithoutCost) {
        public static final DayCogs ZERO = new DayCogs(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);

        DayCogs plus(DayCogs o) {
            return new DayCogs(realCost.add(o.realCost), coveredAmount.add(o.coveredAmount), units.add(o.units),
                    unitsWithoutCost.add(o.unitsWithoutCost));
        }
    }

    /** Costo del producto de un tramo: real + estimado. */
    public record Split(BigDecimal real, BigDecimal estimated, BigDecimal estimatedBase, DayCogs detail) {
        public BigDecimal total() {
            return real.add(estimated);
        }
    }

    /** Detalle diario por sitio en [from, to]; vacío si no hay versiones de costo (todo se estima como antes). */
    public Map<Long, NavigableMap<LocalDate, DayCogs>> daily(Collection<KioskSiteEntity> sites, LocalDate from,
                                                              LocalDate to, Map<Long, LocalDate> goLive) {
        Map<Long, NavigableMap<LocalDate, DayCogs>> out = new HashMap<>();
        if (sites == null || sites.isEmpty() || from == null || to == null || to.isBefore(from) || !hasVersions()) {
            return out;
        }
        Map<Long, KioskSiteEntity> siteByLocation = new HashMap<>();
        for (KioskSiteEntity s : sites) {
            if (s.getLocationId() != null && goLive.get(s.getId()) != null) {
                siteByLocation.put(s.getLocationId(), s);
            }
        }
        if (siteByLocation.isEmpty()) {
            return out;
        }
        try {
            jdbc.query("""
                    WITH vv AS (
                        SELECT DISTINCT ON (effective_from) id, effective_from
                        FROM product_cost_version ORDER BY effective_from, id DESC),
                    vr AS (
                        SELECT id,
                               CASE WHEN ROW_NUMBER() OVER (ORDER BY effective_from) = 1 THEN DATE '1900-01-01'
                                    ELSE effective_from END AS vfrom,
                               COALESCE(LEAD(effective_from) OVER (ORDER BY effective_from), DATE '9999-12-31') AS vto
                        FROM vv),
                    items AS (
                        SELECT s.kiosk_location_id AS loc, s.sale_date AS d, si.product_id, si.color_id,
                               COALESCE(si.quantity, 0) AS q, COALESCE(si.line_total, 0) AS lt,
                               UPPER(COALESCE(si.product_code, p.code, '')) LIKE 'SUM%' AS packaging
                        FROM kiosk_sale s
                        JOIN kiosk_sale_item si ON si.kiosk_sale_id = s.id
                        LEFT JOIN product p ON p.id = si.product_id
                        WHERE s.kiosk_location_id IN (:locs)
                          AND s.sale_date BETWEEN :from AND :to
                          AND s.test_sale = FALSE
                          AND (s.status IS NULL OR UPPER(TRIM(s.status)) NOT IN ('VOID', 'CANCELLED'))),
                    costed AS (
                        SELECT i.loc, i.d, i.q, i.lt, i.packaging, COALESCE(pcc.total_cost, pcd.total_cost) AS unit_cost
                        FROM items i
                        LEFT JOIN vr ON i.d >= vr.vfrom AND i.d < vr.vto
                        LEFT JOIN product_cost pcd ON pcd.version_id = vr.id AND pcd.product_id = i.product_id
                                                  AND pcd.color_id IS NULL
                        LEFT JOIN product_cost pcc ON pcc.version_id = vr.id AND pcc.product_id = i.product_id
                                                  AND pcc.color_id = i.color_id)
                    SELECT loc, d,
                           COALESCE(SUM(q * unit_cost) FILTER (WHERE NOT packaging AND unit_cost > 0), 0) AS real_cost,
                           COALESCE(SUM(lt) FILTER (WHERE packaging OR unit_cost > 0), 0) AS covered,
                           COALESCE(SUM(q) FILTER (WHERE NOT packaging), 0) AS units,
                           COALESCE(SUM(q) FILTER (WHERE NOT packaging AND COALESCE(unit_cost, 0) <= 0), 0) AS units_without
                    FROM costed
                    GROUP BY loc, d
                    """, new MapSqlParameterSource("locs", siteByLocation.keySet()).addValue("from", from).addValue("to", to),
                    rs -> {
                        KioskSiteEntity site = siteByLocation.get(rs.getLong("loc"));
                        LocalDate d = rs.getDate("d").toLocalDate();
                        LocalDate cutoff = site == null ? null : goLive.get(site.getId());
                        if (site == null || cutoff == null || d.isBefore(cutoff)) {
                            return; // antes del go-live manda el histórico (igual que la fuente de ventas)
                        }
                        out.computeIfAbsent(site.getId(), k -> new TreeMap<>()).put(d, new DayCogs(
                                rs.getBigDecimal("real_cost"), rs.getBigDecimal("covered"), rs.getBigDecimal("units"),
                                rs.getBigDecimal("units_without")));
                    });
        } catch (DataAccessException e) {
            log.warn("No se pudo calcular el costo de lo vendido (¿falta migration-costeo-productos.sql?): {}", e.getMessage());
            out.clear();
        }
        return out;
    }

    public boolean hasVersions() {
        try {
            Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM product_cost_version", new MapSqlParameterSource(),
                    Integer.class);
            return n != null && n > 0;
        } catch (DataAccessException e) {
            return false;
        }
    }

    /** Suma el detalle de [from, to] y estima lo que no está cubierto con {@code pct}. */
    public static Split split(BigDecimal sales, NavigableMap<LocalDate, DayCogs> days, LocalDate from, LocalDate to,
                              BigDecimal pct) {
        DayCogs sum = DayCogs.ZERO;
        if (days != null && !days.isEmpty()) {
            for (DayCogs d : days.subMap(from, true, to, true).values()) {
                sum = sum.plus(d);
            }
        }
        BigDecimal v = sales == null ? BigDecimal.ZERO : sales;
        BigDecimal base = v.subtract(sum.coveredAmount()).max(BigDecimal.ZERO);
        BigDecimal estimated = base.multiply(pct == null ? BigDecimal.ZERO : pct);
        return new Split(sum.realCost(), estimated, base, sum);
    }

    // ------------------------------------------------------------------ endpoint del dashboard

    /** Costo de lo vendido para el dashboard de ventas (pestaña Kioskos) y Finanzas; siteId null = todos. */
    @Transactional(readOnly = true)
    public CostOfSalesResponse costOfSales(LocalDate from, LocalDate to, Long siteId) throws BusinessException {
        guard.assertCanViewCostOfSales();
        LocalDate end = to == null ? GuatemalaDateTime.today() : to;
        LocalDate start = from == null ? end.withDayOfMonth(1) : from;
        if (start.isAfter(end)) {
            throw new BusinessException("La fecha inicial no puede ser posterior a la final.");
        }
        if (ChronoUnit.DAYS.between(start, end) + 1 > MAX_DAYS) {
            throw new BusinessException("El periodo no puede pasar de " + MAX_DAYS + " días.");
        }
        List<KioskSiteEntity> included = siteRepository.findAllByExcludeFromReportsFalseOrderBySortOrderAscNameAsc();
        List<KioskSiteEntity> selected = siteId == null ? included
                : included.stream().filter(s -> siteId.equals(s.getId())).toList();
        if (siteId != null && selected.isEmpty()) {
            throw new BusinessException("El kiosco no existe o está excluido de los reportes.");
        }
        Map<Long, LocalDate> goLive = salesSourceResolver.goLiveEffective(included);
        Map<Long, SiteSales> sales = salesSourceResolver.resolve(selected, start, end, goLive);
        Map<Long, NavigableMap<LocalDate, DayCogs>> cogs = daily(selected, start, end, goLive);
        Map<String, BigDecimal> pctByPeriod = productCostPcts(start, end);

        List<CostOfSales> rows = new ArrayList<>();
        Totals total = new Totals();
        for (KioskSiteEntity site : selected) {
            SiteSales ss = sales.get(site.getId());
            if (ss == null || !ss.hasData()) {
                continue;
            }
            Totals t = new Totals();
            for (YearMonth ym = YearMonth.from(start); !ym.isAfter(YearMonth.from(end)); ym = ym.plusMonths(1)) {
                LocalDate a = start.isAfter(ym.atDay(1)) ? start : ym.atDay(1);
                LocalDate b = end.isBefore(ym.atEndOfMonth()) ? end : ym.atEndOfMonth();
                BigDecimal monthSales = ss.totalBetween(a, b);
                if (monthSales.signum() == 0) {
                    continue;
                }
                BigDecimal pct = pctByPeriod.get(site.getId() + ":" + ym);
                Split sp = split(monthSales, cogs.get(site.getId()), a, b, pct);
                t.add(monthSales, sp);
            }
            if (t.sales.signum() == 0) {
                continue;
            }
            rows.add(t.toDto(site.getId(), site.getName()));
            total.merge(t);
        }
        rows.sort(Comparator.comparing(CostOfSales::sales, Comparator.reverseOrder()));
        boolean versions = hasVersions();
        String note = versions
                ? "Costo real = unidades vendidas en POS × costo del producto vigente en la fecha de la venta. "
                + "Histórico sin detalle y productos sin costo se estiman con el % de costo del kiosco."
                : "Aún no hay costos guardados en Costeo de productos: todo el costo es el % estimado.";
        return new CostOfSalesResponse(start, end, total.toDto(null, "Total"), rows, versions, note);
    }

    // ------------------------------------------------------------------ desglose por producto

    /**
     * Costo de lo vendido por producto en [from, to] (solo días del POS desde el go-live de cada kiosco, igual que
     * {@link #daily}); siteIds vacío = todos los kioscos de los reportes. Empaques (SUM*) fuera.
     */
    @Transactional(readOnly = true)
    public CostOfSalesProductsResponse byProduct(LocalDate from, LocalDate to, Collection<Long> siteIds)
            throws BusinessException {
        guard.assertCanViewCostOfSales();
        LocalDate end = to == null ? GuatemalaDateTime.today() : to;
        LocalDate start = from == null ? end.withDayOfMonth(1) : from;
        if (start.isAfter(end)) {
            throw new BusinessException("La fecha inicial no puede ser posterior a la final.");
        }
        if (ChronoUnit.DAYS.between(start, end) + 1 > MAX_DAYS) {
            throw new BusinessException("El periodo no puede pasar de " + MAX_DAYS + " días.");
        }
        List<KioskSiteEntity> included = siteRepository.findAllByExcludeFromReportsFalseOrderBySortOrderAscNameAsc();
        Set<Long> wanted = siteIds == null ? Set.of() : new HashSet<>(siteIds);
        List<KioskSiteEntity> selected = wanted.isEmpty() ? included
                : included.stream().filter(s -> wanted.contains(s.getId())).toList();
        boolean versions = hasVersions();
        List<CostOfSalesProduct> products = new ArrayList<>();
        List<CostOfSalesProduct> withoutCost = new ArrayList<>();
        BigDecimal totalReal = BigDecimal.ZERO;
        BigDecimal totalUnits = BigDecimal.ZERO;
        BigDecimal totalSales = BigDecimal.ZERO;

        Map<Long, LocalDate> goLive = salesSourceResolver.goLiveEffective(included);
        StringBuilder where = new StringBuilder();
        MapSqlParameterSource params = new MapSqlParameterSource("to", end);
        int i = 0;
        for (KioskSiteEntity site : selected) {
            LocalDate live = goLive.get(site.getId());
            if (site.getLocationId() == null || live == null || live.isAfter(end)) {
                continue; // sin POS en el rango: todo es histórico y se estima con el %
            }
            where.append(i == 0 ? "" : " OR ")
                    .append("(s.kiosk_location_id = :l").append(i).append(" AND s.sale_date BETWEEN :f").append(i)
                    .append(" AND :to)");
            params.addValue("l" + i, site.getLocationId());
            params.addValue("f" + i, live.isAfter(start) ? live : start);
            i++;
        }

        List<Object[]> rows = new ArrayList<>();
        if (versions && i > 0) {
            try {
                jdbc.query("""
                        WITH vv AS (
                            SELECT DISTINCT ON (effective_from) id, effective_from
                            FROM product_cost_version ORDER BY effective_from, id DESC),
                        vr AS (
                            SELECT id,
                                   CASE WHEN ROW_NUMBER() OVER (ORDER BY effective_from) = 1 THEN DATE '1900-01-01'
                                        ELSE effective_from END AS vfrom,
                                   COALESCE(LEAD(effective_from) OVER (ORDER BY effective_from), DATE '9999-12-31') AS vto
                            FROM vv),
                        items AS (
                            SELECT si.product_id, s.sale_date AS d, si.color_id,
                                   COALESCE(NULLIF(TRIM(p.code), ''), si.product_code) AS code,
                                   COALESCE(NULLIF(TRIM(p.name), ''), si.product_name) AS name,
                                   COALESCE(si.quantity, 0) AS q, COALESCE(si.line_total, 0) AS lt,
                                   UPPER(COALESCE(si.product_code, p.code, '')) LIKE 'SUM%' AS packaging
                            FROM kiosk_sale s
                            JOIN kiosk_sale_item si ON si.kiosk_sale_id = s.id
                            LEFT JOIN product p ON p.id = si.product_id
                            WHERE (""" + where + """
                        )
                              AND s.test_sale = FALSE
                              AND (s.status IS NULL OR UPPER(TRIM(s.status)) NOT IN ('VOID', 'CANCELLED'))),
                        costed AS (
                            SELECT i.product_id, i.code, i.name, i.q, i.lt, i.packaging,
                                   COALESCE(pcc.total_cost, pcd.total_cost) AS unit_cost
                            FROM items i
                            LEFT JOIN vr ON i.d >= vr.vfrom AND i.d < vr.vto
                            LEFT JOIN product_cost pcd ON pcd.version_id = vr.id AND pcd.product_id = i.product_id
                                                      AND pcd.color_id IS NULL
                            LEFT JOIN product_cost pcc ON pcc.version_id = vr.id AND pcc.product_id = i.product_id
                                                      AND pcc.color_id = i.color_id)
                        SELECT product_id, MAX(code) AS code, MAX(name) AS name,
                               COALESCE(SUM(q), 0) AS units,
                               COALESCE(SUM(lt), 0) AS sales,
                               COALESCE(SUM(q * unit_cost) FILTER (WHERE unit_cost > 0), 0) AS real_cost,
                               COALESCE(SUM(lt) FILTER (WHERE unit_cost > 0), 0) AS sales_costed,
                               COALESCE(SUM(q) FILTER (WHERE COALESCE(unit_cost, 0) <= 0), 0) AS units_without,
                               COALESCE(SUM(lt) FILTER (WHERE COALESCE(unit_cost, 0) <= 0), 0) AS sales_without
                        FROM costed
                        WHERE NOT packaging
                        GROUP BY product_id
                        """, params, rs -> {
                    rows.add(new Object[]{rs.getLong("product_id"), rs.getString("code"), rs.getString("name"),
                            rs.getBigDecimal("units"), rs.getBigDecimal("sales"), rs.getBigDecimal("real_cost"),
                            rs.getBigDecimal("sales_costed"), rs.getBigDecimal("units_without"),
                            rs.getBigDecimal("sales_without")});
                });
            } catch (DataAccessException e) {
                log.warn("No se pudo calcular el costo de lo vendido por producto: {}", e.getMessage());
                rows.clear();
            }
        }
        for (Object[] r : rows) {
            totalReal = totalReal.add((BigDecimal) r[5]);
            totalUnits = totalUnits.add((BigDecimal) r[3]);
            totalSales = totalSales.add((BigDecimal) r[4]);
        }
        for (Object[] r : rows) {
            BigDecimal units = (BigDecimal) r[3];
            BigDecimal real = (BigDecimal) r[5];
            BigDecimal salesCosted = (BigDecimal) r[6];
            BigDecimal unitsWithout = (BigDecimal) r[7];
            BigDecimal costedUnits = units.subtract(unitsWithout);
            CostOfSalesProduct dto = new CostOfSalesProduct((Long) r[0], (String) r[1], (String) r[2],
                    units.setScale(0, RoundingMode.HALF_UP), r2((BigDecimal) r[4]), r2(real),
                    costedUnits.signum() > 0 ? real.divide(costedUnits, 2, RoundingMode.HALF_UP) : null,
                    ratio(real, salesCosted), ratio(real, totalReal),
                    unitsWithout.setScale(0, RoundingMode.HALF_UP), r2((BigDecimal) r[8]));
            if (real.signum() > 0) {
                products.add(dto);
            }
            if (unitsWithout.signum() > 0) {
                withoutCost.add(dto);
            }
        }
        products.sort(Comparator.comparing(CostOfSalesProduct::realCost, Comparator.reverseOrder()));
        withoutCost.sort(Comparator.comparing(CostOfSalesProduct::salesWithoutCost, Comparator.reverseOrder()));
        String note = versions
                ? "Solo ventas del POS: unidades × costo del producto vigente en la fecha de la venta. El histórico "
                + "sin detalle y los productos sin costo se estiman con el % del kiosco y no salen aquí. Empaques fuera."
                : "Aún no hay costos guardados en Costeo de productos: no hay costo por producto.";
        return new CostOfSalesProductsResponse(start, end, r2(totalReal), totalUnits.setScale(0, RoundingMode.HALF_UP),
                r2(totalSales), products, withoutCost, versions, note);
    }

    /** % de costo del producto por "siteId:YYYY-MM" de los años del rango. */
    private Map<String, BigDecimal> productCostPcts(LocalDate from, LocalDate to) {
        Map<String, BigDecimal> out = new HashMap<>();
        for (int y = from.getYear(); y <= to.getYear(); y++) {
            for (KioskPeriodConfigEntity c : configRepository.findByPeriodYear(y)) {
                if (c.getProductCostPct() != null) {
                    out.put(c.getSiteId() + ":" + YearMonth.of(c.getPeriodYear(), c.getPeriodMonth()), c.getProductCostPct());
                }
            }
        }
        return out;
    }

    private static final class Totals {
        BigDecimal sales = BigDecimal.ZERO;
        BigDecimal real = BigDecimal.ZERO;
        BigDecimal estimated = BigDecimal.ZERO;
        BigDecimal covered = BigDecimal.ZERO;
        BigDecimal units = BigDecimal.ZERO;
        BigDecimal unitsWithout = BigDecimal.ZERO;

        void add(BigDecimal monthSales, Split sp) {
            sales = sales.add(monthSales);
            real = real.add(sp.real());
            estimated = estimated.add(sp.estimated());
            covered = covered.add(monthSales.subtract(sp.estimatedBase()));
            units = units.add(sp.detail().units());
            unitsWithout = unitsWithout.add(sp.detail().unitsWithoutCost());
        }

        void merge(Totals o) {
            sales = sales.add(o.sales);
            real = real.add(o.real);
            estimated = estimated.add(o.estimated);
            covered = covered.add(o.covered);
            units = units.add(o.units);
            unitsWithout = unitsWithout.add(o.unitsWithout);
        }

        CostOfSales toDto(Long siteId, String name) {
            BigDecimal cost = real.add(estimated);
            return new CostOfSales(siteId, name, r2(sales), r2(cost), r2(real), r2(estimated), ratio(cost, sales),
                    ratio(covered, sales), units.setScale(0, RoundingMode.HALF_UP),
                    unitsWithout.setScale(0, RoundingMode.HALF_UP));
        }
    }

    static BigDecimal ratio(BigDecimal a, BigDecimal b) {
        return b == null || b.signum() == 0 ? null : a.divide(b, 4, RoundingMode.HALF_UP);
    }

    static BigDecimal r2(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }
}
