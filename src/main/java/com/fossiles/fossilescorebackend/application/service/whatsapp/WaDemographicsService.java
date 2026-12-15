package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Date;
import java.sql.Types;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Resultados › «¿Quién compra en los kioscos?»: sexo y edad de los compradores. Solo devuelve agregados.
 * <p><b>Corte</b>: cuenta desde RESULTS_DEMOGRAPHICS_FROM (el día en que el remarketing ya llegaba a todos los
 * kioscos); el período elegido nunca lo adelanta.</p>
 * <p>La venta se une a la ficha del cliente por el celular (últimos 8 dígitos). Una persona cuenta una vez, en el rango
 * de edad de su última compra. Las boletas de cambio no cuentan: no son compras nuevas y su total es solo la
 * diferencia.</p>
 * <p>{@code sale_date} ya es la fecha de Guatemala, por eso aquí no se convierten horas.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaDemographicsService {

    private static final ZoneId GUATEMALA = ZoneId.of("America/Guatemala");
    private static final List<String> GENDERS = List.of("MUJER", "HOMBRE");
    private static final List<String> AGES = List.of("U18", "18-24", "25-34", "35-44", "45-54", "55+");

    private final JdbcTemplate jdbc;
    private final WaSettingsService settings;
    private final WaAccessGuard guard;
    private final WaStore store;

    /** {BY} = año de nacimiento, o NULL si todavía falta la columna (script 06). Es texto fijo, nunca del usuario. */
    private static final String BASE = """
            WITH raw AS (
              SELECT s.id, s.sale_date, COALESCE(s.total_amount, 0) AS amount,
                     RIGHT(REGEXP_REPLACE(COALESCE(s.phone, ''), '\\D', '', 'g'), 8) AS p8,
                     (COALESCE(s.promotion_name, '') LIKE 'Boleta de cambio%'
                       OR EXISTS (SELECT 1 FROM kiosk_exchange_slip x WHERE x.new_sale_id = s.id)) AS is_exchange
                FROM kiosk_sale s
               WHERE COALESCE(s.status, '') <> 'VOID' AND (:includeTest OR NOT COALESCE(s.test_sale, FALSE))
                 AND s.sale_date >= CAST(:from AS DATE) AND s.sale_date <= CAST(:to AS DATE)
                 AND (:allKiosks OR s.kiosk_location_id = :kioskId)
            ),
            prof AS (
              SELECT c.p8,
                     CASE WHEN COUNT(DISTINCT c.gender) = 1 THEN MIN(c.gender) END AS gender,
                     CASE WHEN COUNT(DISTINCT c.birth_year) = 1 THEN MIN(c.birth_year) END AS birth_year,
                     CASE WHEN COUNT(DISTINCT c.mmdd) = 1 THEN MIN(c.mmdd) END AS mmdd
                FROM (SELECT RIGHT(REGEXP_REPLACE(COALESCE(CASE WHEN phone LIKE 'fb:%' OR phone LIKE 'ig:%'
                                                               THEN customer_phone ELSE phone END, ''), '\\D', '', 'g'), 8) AS p8,
                             CASE WHEN gender IN ('HOMBRE', 'MUJER') THEN gender END AS gender,
                             {BY} AS birth_year,
                             birth_month * 100 + birth_day AS mmdd
                        FROM wa_contact) c
               WHERE LENGTH(c.p8) = 8
               GROUP BY c.p8
            ),
            aged AS (
              SELECT s.id, s.sale_date, s.amount, s.p8, p.gender,
                     CAST(EXTRACT(YEAR FROM s.sale_date) AS INTEGER) - p.birth_year
                       - CASE WHEN CAST(EXTRACT(MONTH FROM s.sale_date) * 100 + EXTRACT(DAY FROM s.sale_date) AS INTEGER) < p.mmdd
                              THEN 1 ELSE 0 END AS age
                FROM raw s LEFT JOIN prof p ON p.p8 = s.p8
               WHERE NOT s.is_exchange
            ),
            seg AS (
              SELECT a.*, CASE WHEN age IS NULL OR age < 12 OR age > 99 THEN NULL
                               WHEN age < 18 THEN 'U18'
                               WHEN age <= 24 THEN '18-24'
                               WHEN age <= 34 THEN '25-34'
                               WHEN age <= 44 THEN '35-44'
                               WHEN age <= 54 THEN '45-54'
                               ELSE '55+' END AS age_band
                FROM aged a
            ),
            people AS (
              SELECT p8, MIN(gender) AS gender, (ARRAY_AGG(age_band ORDER BY sale_date DESC, id DESC))[1] AS age_band,
                     COUNT(*) AS sales, SUM(amount) AS amount
                FROM seg WHERE LENGTH(p8) = 8 GROUP BY p8
            )
            """;

    private static final String COVERAGE = """
            SELECT COUNT(*) AS sales, COALESCE(SUM(amount), 0) AS amount,
                   COUNT(*) FILTER (WHERE LENGTH(p8) = 8) AS with_phone,
                   COUNT(*) FILTER (WHERE gender IS NOT NULL) AS with_gender,
                   COUNT(*) FILTER (WHERE age_band IS NOT NULL) AS with_age,
                   (SELECT COUNT(*) FROM people) AS people,
                   (SELECT COUNT(*) FROM people WHERE gender IS NOT NULL) AS people_gender,
                   (SELECT COUNT(*) FROM people WHERE age_band IS NOT NULL) AS people_age,
                   (SELECT COUNT(*) FROM people WHERE gender IS NOT NULL AND age_band IS NOT NULL) AS people_both,
                   (SELECT COUNT(*) FROM raw WHERE is_exchange) AS exchange_excluded
              FROM seg
            """;

    private static final String SEGMENTS = """
            SELECT 'gender' AS dim, gender, CAST(NULL AS VARCHAR) AS age,
                   COUNT(*) AS people, SUM(sales) AS sales, SUM(amount) AS amount
              FROM people WHERE gender IS NOT NULL GROUP BY gender
            UNION ALL
            SELECT 'age', CAST(NULL AS VARCHAR), age_band, COUNT(*), SUM(sales), SUM(amount)
              FROM people WHERE age_band IS NOT NULL GROUP BY age_band
            UNION ALL
            SELECT 'cross', gender, age_band, COUNT(*), SUM(sales), SUM(amount)
              FROM people WHERE gender IS NOT NULL AND age_band IS NOT NULL GROUP BY gender, age_band
            """;

    /** Kioscos con ventas en el período, para el filtro. */
    private static final String KIOSKS = """
            SELECT l.id, l.name FROM kiosk_sale s JOIN locations l ON l.id = s.kiosk_location_id
             WHERE COALESCE(s.status, '') <> 'VOID' AND (:includeTest OR NOT COALESCE(s.test_sale, FALSE))
               AND s.sale_date >= CAST(:from AS DATE) AND s.sale_date <= CAST(:to AS DATE)
             GROUP BY l.id, l.name ORDER BY l.name
            """;

    public Map<String, Object> demographics(LocalDate from, LocalDate to, Long kioskId, boolean includeTest) throws BusinessException {
        guard.assertCanView();
        Map<String, Object> out = new LinkedHashMap<>();
        if (!settings.tablesReady()) {
            out.put("tablesReady", false);
            return out;
        }
        LocalDate end = to == null ? LocalDate.now(GUATEMALA) : to;
        LocalDate requested = from == null ? end.minusDays(29) : from;
        if (requested.isAfter(end)) {
            throw new BusinessException("La fecha inicial es posterior a la final.");
        }
        LocalDate cutoff = settings.demographicsFrom();
        LocalDate start = requested.isBefore(cutoff) ? cutoff : requested;
        boolean yearReady = store.birthYearReady();
        out.put("tablesReady", true);
        out.put("cutoff", cutoff.toString());
        out.put("from", start.toString());
        out.put("to", end.toString());
        out.put("clipped", requested.isBefore(cutoff));
        out.put("beforeCutoff", end.isBefore(cutoff));
        out.put("birthYearReady", yearReady);
        if (end.isBefore(cutoff)) {
            return out;
        }

        // Tipos explícitos: PostgreSQL no puede deducir el de un parámetro suelto. kioskId nunca va en null.
        MapSqlParameterSource p = new MapSqlParameterSource()
                .addValue("from", Date.valueOf(start), Types.DATE)
                .addValue("to", Date.valueOf(end), Types.DATE)
                .addValue("includeTest", includeTest, Types.BOOLEAN)
                .addValue("allKiosks", kioskId == null, Types.BOOLEAN)
                .addValue("kioskId", kioskId == null ? -1L : kioskId, Types.BIGINT);
        NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(jdbc);
        String base = BASE.replace("{BY}", yearReady ? "birth_year" : "CAST(NULL AS SMALLINT)");

        out.put("coverage", named.queryForMap(base + COVERAGE, p));
        List<Map<String, Object>> rows = named.queryForList(base + SEGMENTS, p);
        out.put("gender", pick(rows, "gender", "gender", GENDERS));
        out.put("age", pick(rows, "age", "age", AGES));
        out.put("cross", pick(rows, "cross", "age", AGES));
        out.put("kiosks", kiosks(named, p));
        return out;
    }

    /** Las filas de una dimensión, en el orden en que se muestran. */
    private static List<Map<String, Object>> pick(List<Map<String, Object>> rows, String dim, String field, List<String> order) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String key : order) {
            for (Map<String, Object> row : rows) {
                if (dim.equals(row.get("dim")) && key.equals(row.get(field))) {
                    Map<String, Object> item = new LinkedHashMap<>(row);
                    item.remove("dim");
                    out.add(item);
                }
            }
        }
        return out;
    }

    /** Si falla la lista de kioscos, el bloque sale igual, sin filtro. */
    private List<Map<String, Object>> kiosks(NamedParameterJdbcTemplate named, MapSqlParameterSource p) {
        try {
            return named.queryForList(KIOSKS, p);
        } catch (Exception ex) {
            log.warn("Perfil de compradores: no se pudo cargar la lista de kioscos: {}", ex.getMessage());
            return List.of();
        }
    }
}
