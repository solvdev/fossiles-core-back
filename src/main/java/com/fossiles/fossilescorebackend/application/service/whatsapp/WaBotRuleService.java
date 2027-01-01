package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import java.sql.PreparedStatement;
import java.sql.Types;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reglas del bot que crea Marketing desde Configuración > Reglas del bot (tabla {@code wa_bot_rule}).
 * <p>
 * Las reglas solo RECORTAN lo que devuelven las herramientas del bot (qué productos se ofrecen, cómo se llama cada uno,
 * qué colores se fabrican, qué kioscos cuentan) o deciden cuándo pasar a una asesora. Nunca le abren datos nuevos: el
 * bot sigue viendo solo lo de venta en línea, y lo que nunca se dice (códigos, costos, bodega, datos internos) está fijo
 * en el código y ninguna regla lo puede apagar. Las condiciones son campos y operadores de una lista cerrada; los
 * valores pasan por un filtro de caracteres antes de ir a SQL (no se acepta SQL escrito a mano).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaBotRuleService {

    public static final String NO_OFRECER = "NO_OFRECER";
    public static final String MARCA = "MARCA";
    public static final String QUITAR_PALABRA = "QUITAR_PALABRA";
    public static final String NO_ES_MARCA = "NO_ES_MARCA";
    public static final String COLORES = "COLORES";
    public static final String UBICACION_NO_CUENTA = "UBICACION_NO_CUENTA";
    public static final String PASAR_ASESORA = "PASAR_ASESORA";
    public static final String INSTRUCCION = "INSTRUCCION";
    static final List<String> KINDS = List.of(NO_OFRECER, MARCA, QUITAR_PALABRA, NO_ES_MARCA, COLORES, UBICACION_NO_CUENTA,
            PASAR_ASESORA, INSTRUCCION);

    /** Campos y operadores permitidos en las condiciones (lo mismo se muestra en la pantalla). */
    static final Map<String, List<String>> FIELDS = new LinkedHashMap<>();

    static {
        FIELDS.put("CODIGO", List.of("EMPIEZA", "ES", "CONTIENE"));
        FIELDS.put("NOMBRE", List.of("CONTIENE", "EMPIEZA"));
        FIELDS.put("CATEGORIA", List.of("ES"));
        FIELDS.put("CINCHO", List.of("ES"));
        FIELDS.put("TIPO_CINCHO", List.of("ES"));
        FIELDS.put("PUBLICO", List.of("ES"));
        FIELDS.put("COLOR", List.of("ES"));
        FIELDS.put("PRECIO", List.of("MENOR", "MAYOR"));
        FIELDS.put("ENTRECUEROS", List.of("ES", "SIN_MOVIMIENTO_DIAS"));
        FIELDS.put("SIN_VENTAS_DIAS", List.of("MAYOR"));
    }

    static final String DEFAULT_HANDOFF_MESSAGE = "Con gusto, en un momento un asesor de Fossiles te escribe por aquí 😊";
    private static final long TTL_MS = 60 * 1000L;
    private static final int MAX_VALUE = 2000;
    private static final int MAX_CONDITIONS = 8;
    private static final String NORM = "LOWER(TRANSLATE(%s, 'ÁÉÍÓÚÜÑáéíóúüñ', 'AEIOUUNaeiouun'))";
    private static final String COLUMNS = "r.id, r.kind, r.name, r.conditions, r.value, r.keywords, r.priority, r.active, "
            + "r.note, r.system_key, r.created_at, r.updated_at, "
            + "TRIM(CONCAT(cu.first_name, ' ', cu.last_name)) AS created_by_name, "
            + "TRIM(CONCAT(uu.first_name, ' ', uu.last_name)) AS updated_by_name";

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final WaAccessGuard guard;

    private volatile Compiled compiled;
    private volatile long compiledAt;

    public record Condition(String field, String op, String value) {
    }

    public record Rule(long id, String kind, String name, List<Condition> conditions, String value, String keywords,
                       int priority, boolean active) {
    }

    /**
     * Reglas ya convertidas en lo que usan las herramientas del bot. {@code active}: condición SQL sobre {@code p}
     * (producto) de lo que se puede ofrecer; {@code realKiosk}: sobre {@code l} (ubicación); {@code colorText}: colores
     * que se fabrican normalizados para buscar; {@code colorDisplay}: los mismos para mostrar, o NULL si van por receta.
     */
    public record Compiled(List<String> excludeBrands, List<String> stripWords, Set<String> notBrands,
                           List<String> excludedLocations, String active, String realKiosk, String colorText,
                           String colorDisplay, List<Rule> handoffs, List<Rule> instructions, long builtAt) {
    }

    private volatile boolean tableReady;

    public boolean ready() {
        if (tableReady) {
            return true;
        }
        try {
            tableReady = Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM information_schema.tables WHERE table_name = 'wa_bot_rule')", Boolean.class));
            return tableReady;
        } catch (Exception ex) {
            return false;
        }
    }

    // ------------------------------------------------------------------ pantalla

    public Map<String, Object> list() throws BusinessException {
        guard.assertCanView();
        Map<String, Object> out = new LinkedHashMap<>();
        boolean ready = ready();
        out.put("ready", ready);
        out.put("rules", ready ? jdbc.queryForList("SELECT " + COLUMNS + " FROM wa_bot_rule r "
                + "LEFT JOIN users cu ON cu.id = r.created_by LEFT JOIN users uu ON uu.id = r.updated_by "
                + "ORDER BY r.kind, r.priority, r.id").stream().map(this::withConditions).toList() : List.of());
        out.put("fields", FIELDS);
        out.put("categories", jdbc.queryForList("SELECT name FROM product_category ORDER BY name", String.class));
        out.put("locations", jdbc.queryForList("SELECT code, name FROM locations WHERE categoria = 'KIOSKO' ORDER BY code"));
        out.put("offered", offeredCount(compiled()));
        return out;
    }

    public Map<String, Object> save(Map<String, Object> in) throws BusinessException {
        guard.assertCanEdit();
        if (!ready()) {
            throw new BusinessException("Falta correr el script de WhatsApp (tabla wa_bot_rule).");
        }
        Rule rule = parse(in);
        String conditionsJson = rule.conditions().isEmpty() ? null : toJson(rule.conditions());
        String note = clean(in.get("note"), 500);
        Long userId = guard.currentUserId();
        Long id = rule.id() > 0 ? rule.id() : null;
        if (id == null) {
            KeyHolder keys = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement("INSERT INTO wa_bot_rule (kind, name, conditions, value, keywords, "
                        + "priority, active, note, created_by, updated_by, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NOW(), NOW())", new String[]{"id"});
                ps.setString(1, rule.kind());
                ps.setString(2, rule.name());
                ps.setString(3, conditionsJson);
                ps.setString(4, rule.value());
                ps.setString(5, rule.keywords());
                ps.setInt(6, rule.priority());
                ps.setBoolean(7, rule.active());
                ps.setString(8, note);
                if (userId == null) {
                    ps.setNull(9, Types.BIGINT);
                    ps.setNull(10, Types.BIGINT);
                } else {
                    ps.setLong(9, userId);
                    ps.setLong(10, userId);
                }
                return ps;
            }, keys);
            id = keys.getKey() == null ? null : keys.getKey().longValue();
        } else {
            int n = jdbc.update("UPDATE wa_bot_rule SET kind = ?, name = ?, conditions = ?, value = ?, keywords = ?, priority = ?, "
                            + "active = ?, note = ?, updated_by = ?, updated_at = NOW() WHERE id = ?", rule.kind(), rule.name(),
                    conditionsJson, rule.value(), rule.keywords(), rule.priority(), rule.active(), note, userId, id);
            if (n == 0) {
                throw new BusinessException("Esa regla ya no existe.");
            }
        }
        invalidate();
        return jdbc.queryForList("SELECT " + COLUMNS + " FROM wa_bot_rule r LEFT JOIN users cu ON cu.id = r.created_by "
                + "LEFT JOIN users uu ON uu.id = r.updated_by WHERE r.id = ?", id).stream().map(this::withConditions)
                .findFirst().orElseThrow();
    }

    public void delete(long id) throws BusinessException {
        guard.assertCanEdit();
        if (ready()) {
            jdbc.update("DELETE FROM wa_bot_rule WHERE id = ?", id);
            invalidate();
        }
    }

    /**
     * Qué haría la regla antes de guardarla: productos que el bot dejaría de ofrecer, nombres que cambian, colores,
     * ubicaciones o si un mensaje de prueba la activa. Se compara contra las reglas activas SIN esta (si se edita).
     */
    public Map<String, Object> preview(Map<String, Object> in) throws BusinessException {
        guard.assertCanView();
        Rule rule = parse(in);
        Compiled base = compile(loadRules().stream().filter(r -> r.id() != rule.id()).toList(), System.currentTimeMillis());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", rule.kind());
        out.put("offeredNow", offeredCount(base));
        switch (rule.kind()) {
            case NO_OFRECER -> productsPreview(out, base.active(), conditionSql(rule.conditions(), base.excludedLocations()), null);
            case MARCA -> productsPreview(out, base.active(), brandMatchSql(words(rule.value(), true)), null);
            case QUITAR_PALABRA -> {
                List<String> w = words(rule.value(), true);
                productsPreview(out, base.active(), brandMatchSql(w), stripSql(w));
            }
            case COLORES -> productsPreview(out, base.active(), conditionSql(rule.conditions(), base.excludedLocations()), null);
            case UBICACION_NO_CUENTA -> {
                List<String> codes = words(rule.value(), true);
                List<Map<String, Object>> found = codes.isEmpty() ? List.of() : jdbc.queryForList(
                        "SELECT code, name, categoria FROM locations WHERE UPPER(code) IN (" + sqlList(codes) + ") ORDER BY code");
                Set<String> known = new LinkedHashSet<>();
                found.forEach(r -> known.add(String.valueOf(r.get("code")).toUpperCase(Locale.ROOT)));
                out.put("locations", found);
                out.put("unknown", codes.stream().filter(c -> !known.contains(c)).toList());
            }
            case NO_ES_MARCA -> out.put("message", "Estas palabras del stock de Entrecueros ya no se quitarán del nombre.");
            default -> {
                String sample = clean(in.get("sample"), 500);
                if (sample != null) {
                    out.put("sample", sample);
                    out.put("matches", matchesKeywords(rule.keywords(), sample));
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ bot

    /** Reglas compiladas para las herramientas; se releen cada minuto o al guardar. Sin tabla: las de fábrica. */
    public Compiled compiled() {
        long now = System.currentTimeMillis();
        Compiled current = compiled;
        if (current != null && now - compiledAt < TTL_MS) {
            return current;
        }
        Compiled built;
        try {
            built = compile(loadRules(), now);
        } catch (Exception ex) {
            log.warn("WhatsApp: no se pudieron leer las reglas del bot, se usan las de fábrica: {}", ex.getMessage());
            built = compile(defaults(), now);
        }
        compiled = built;
        compiledAt = now;
        return built;
    }

    /** Regla «pasar a asesora» que activa el mensaje del cliente, si alguna. */
    public Optional<Rule> handoffFor(String customerText) {
        if (customerText == null || customerText.isBlank()) {
            return Optional.empty();
        }
        return compiled().handoffs().stream().filter(r -> matchesKeywords(r.keywords(), customerText)).findFirst();
    }

    /** Mensaje que se le manda al cliente al pasar por una regla. */
    public static String handoffMessage(Rule rule) {
        return rule.value() == null || rule.value().isBlank() ? DEFAULT_HANDOFF_MESSAGE : rule.value();
    }

    /** Instrucciones de Marketing para el prompt: las que no tienen palabras clave y las que el cliente mencionó. */
    public List<String> instructionsFor(String recentCustomerText) {
        List<String> out = new ArrayList<>();
        for (Rule r : compiled().instructions()) {
            if (r.keywords() == null || r.keywords().isBlank() || matchesKeywords(r.keywords(), recentCustomerText)) {
                out.add(r.value());
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ compilar

    private void invalidate() {
        compiled = null;
        compiledAt = 0;
    }

    private List<Rule> loadRules() {
        if (!ready()) {
            return defaults();
        }
        return jdbc.queryForList("SELECT id, kind, name, conditions, value, keywords, priority, active FROM wa_bot_rule "
                        + "WHERE active ORDER BY priority, id").stream()
                .map(r -> new Rule(((Number) r.get("id")).longValue(), String.valueOf(r.get("kind")), String.valueOf(r.get("name")),
                        conditions(r.get("conditions")), (String) r.get("value"), (String) r.get("keywords"),
                        r.get("priority") instanceof Number n ? n.intValue() : 100, true))
                .toList();
    }

    Compiled compile(List<Rule> rules, long now) {
        List<String> excludeBrands = new ArrayList<>();
        Set<String> strip = new LinkedHashSet<>();
        Set<String> notBrands = new LinkedHashSet<>();
        Set<String> locations = new LinkedHashSet<>();
        for (Rule r : rules) {
            switch (r.kind()) {
                case MARCA -> {
                    excludeBrands.addAll(words(r.value(), true));
                    strip.addAll(words(r.value(), true));
                }
                case QUITAR_PALABRA -> strip.addAll(words(r.value(), true));
                case NO_ES_MARCA -> notBrands.addAll(words(r.value(), true));
                case UBICACION_NO_CUENTA -> locations.addAll(words(r.value(), true));
                default -> {
                }
            }
        }
        List<String> locs = new ArrayList<>(locations);
        StringBuilder active = new StringBuilder("COALESCE(UPPER(p.status), 'ACTIVE') NOT IN ('INACTIVE','INACTIVO','INACTIVA',"
                + "'DISCONTINUED','DESCONTINUADO') AND COALESCE(p.sale_price, 0) > 0");
        if (!excludeBrands.isEmpty()) {
            active.append(" AND NOT ").append(brandMatchSql(excludeBrands));
        }
        StringBuilder colorText = new StringBuilder("(CASE");
        StringBuilder colorDisplay = new StringBuilder("(CASE");
        boolean anyColor = false;
        List<Rule> handoffs = new ArrayList<>();
        List<Rule> instructions = new ArrayList<>();
        List<Rule> ordered = new ArrayList<>(rules);
        ordered.sort(Comparator.comparingInt(Rule::priority).thenComparingLong(Rule::id));
        for (Rule r : ordered) {
            switch (r.kind()) {
                case NO_OFRECER -> {
                    String cond = conditionSql(r.conditions(), locs);
                    if (cond != null) {
                        active.append(" AND NOT COALESCE(").append(cond).append(", false)");
                    }
                }
                case COLORES -> {
                    String cond = conditionSql(r.conditions(), locs);
                    List<String> colors = words(r.value(), false);
                    if (cond != null && !colors.isEmpty()) {
                        anyColor = true;
                        colorText.append(" WHEN ").append(cond).append(" THEN '").append(plain(String.join(" ", colors))).append("'");
                        colorDisplay.append(" WHEN ").append(cond).append(" THEN '")
                                .append(String.join("|", colors).replace("'", "''")).append("'");
                    }
                }
                case PASAR_ASESORA -> {
                    if (r.keywords() != null && !r.keywords().isBlank()) {
                        handoffs.add(r);
                    }
                }
                case INSTRUCCION -> {
                    if (r.value() != null && !r.value().isBlank()) {
                        instructions.add(r);
                    }
                }
                default -> {
                }
            }
        }
        String recipe = "COALESCE((SELECT STRING_AGG(" + String.format(NORM, "co.name") + ", ' ') FROM product_variant_leather v "
                + "JOIN colors co ON co.id = v.color_id WHERE v.product_id = p.id), '')";
        String text = anyColor ? colorText.append(" ELSE ").append(recipe).append(" END)").toString() : recipe;
        String display = anyColor ? colorDisplay.append(" ELSE NULL END)").toString() : "NULL";
        List<String> stripSorted = new ArrayList<>(strip);
        stripSorted.sort((a, b) -> b.length() - a.length());
        return new Compiled(List.copyOf(excludeBrands), List.copyOf(stripSorted), Set.copyOf(notBrands), List.copyOf(locs),
                active.toString(), realKioskSql("l", locs), text, display, List.copyOf(handoffs), List.copyOf(instructions), now);
    }

    /** Condición SQL (sobre p) de una lista de condiciones unidas con «y»; NULL si no hay ninguna válida. */
    String conditionSql(List<Condition> conditions, List<String> excludedLocations) {
        List<String> parts = new ArrayList<>();
        for (Condition c : conditions) {
            String sql = conditionSql(c, excludedLocations);
            if (sql != null) {
                parts.add(sql);
            }
        }
        return parts.isEmpty() ? null : "(" + String.join(" AND ", parts) + ")";
    }

    private String conditionSql(Condition c, List<String> locs) {
        List<String> values = words(c.value(), true);
        String first = values.isEmpty() ? null : values.get(0);
        String isCincho = "(p.category_id IN (SELECT pc.id FROM product_category pc WHERE UPPER(pc.name) LIKE 'CINCHO%') "
                + "OR p.cincho_type IS NOT NULL OR COALESCE(p.cincho_for_kids, false))";
        return switch (c.field() + ":" + c.op()) {
            case "CODIGO:EMPIEZA" -> first == null ? null : anyOf(values, v -> "p.code ILIKE '" + likeEscape(v) + "%'");
            case "CODIGO:CONTIENE" -> first == null ? null : anyOf(values, v -> "p.code ILIKE '%" + likeEscape(v) + "%'");
            case "CODIGO:ES" -> first == null ? null : "UPPER(p.code) IN (" + sqlList(values) + ")";
            case "NOMBRE:CONTIENE" -> first == null ? null
                    : anyOf(values, v -> String.format(NORM, "p.name") + " LIKE '%" + likeEscape(plain(v)) + "%'");
            case "NOMBRE:EMPIEZA" -> first == null ? null
                    : anyOf(values, v -> String.format(NORM, "p.name") + " LIKE '" + likeEscape(plain(v)) + "%'");
            case "CATEGORIA:ES" -> first == null ? null
                    : "p.category_id IN (SELECT pc.id FROM product_category pc WHERE UPPER(pc.name) IN (" + sqlList(values) + "))";
            case "CINCHO:ES" -> "NO".equals(first) ? "NOT " + isCincho : isCincho;
            case "TIPO_CINCHO:ES" -> first == null ? null : "UPPER(COALESCE(p.cincho_type, '')) IN (" + sqlList(values) + ")";
            case "PUBLICO:ES" -> first == null ? null : anyOf(values, WaBotRuleService::audienceSql);
            case "COLOR:ES" -> first == null ? null : "EXISTS (SELECT 1 FROM product_variant_leather v JOIN colors co ON co.id = "
                    + "v.color_id WHERE v.product_id = p.id AND " + String.format(NORM, "co.name") + " IN ("
                    + sqlList(values.stream().map(WaBotRuleService::plain).toList()) + "))";
            case "PRECIO:MENOR" -> decimal(first) == null ? null : "COALESCE(p.sale_price, 0) < " + decimal(first).toPlainString();
            case "PRECIO:MAYOR" -> decimal(first) == null ? null : "COALESCE(p.sale_price, 0) > " + decimal(first).toPlainString();
            case "ENTRECUEROS:ES" -> "NO".equals(first) ? "NOT COALESCE(p.entrecueros_enabled, false)"
                    : "COALESCE(p.entrecueros_enabled, false)";
            case "ENTRECUEROS:SIN_MOVIMIENTO_DIAS" -> entrecuerosOnlySql(days(first, 365), locs);
            case "SIN_VENTAS_DIAS:MAYOR" -> noSalesSql(days(first, 180), locs);
            default -> null;
        };
    }

    private static String audienceSql(String v) {
        String kids = "COALESCE(p.cincho_for_kids, false)";
        String aud = "UPPER(COALESCE(p.audience_category, ''))";
        return switch (v) {
            case "NIÑO", "NINO" -> "(" + kids + " AND " + aud + " <> 'DAMA')";
            case "NIÑA", "NINA" -> "(" + kids + " AND " + aud + " <> 'CABALLERO')";
            default -> "(NOT " + kids + " AND " + aud + " = '" + v.replace("'", "''") + "')";
        };
    }

    /** Solo de Entrecueros: sin stock en Bodega PT ni en kiosco real, y sin ventas fuera de Entrecueros en N días. */
    private static String entrecuerosOnlySql(int days, List<String> locs) {
        return "(COALESCE(p.entrecueros_enabled, false) "
                + "AND NOT EXISTS (SELECT 1 FROM product_inventory_location xa JOIN locations la ON la.id = xa.location_id "
                + "WHERE xa.product_id = p.id AND la.code = 'BODEGA_PT' AND xa.quantity > 0) "
                + "AND NOT EXISTS (SELECT 1 FROM kiosco_stock ka JOIN locations la ON la.id = ka.location_id WHERE ka.product_id = p.id "
                + "AND ka.current_stock > 0 AND " + realKioskSql("la", locs) + ") "
                + "AND " + noSalesSql(days, locs) + ")";
    }

    /** Sin ventas en línea ni en kioscos reales en N días. */
    private static String noSalesSql(int days, List<String> locs) {
        return "(NOT EXISTS (SELECT 1 FROM online_sale oa WHERE oa.product_id = p.id AND oa.sale_date >= CURRENT_DATE - " + days + ") "
                + "AND NOT EXISTS (SELECT 1 FROM kiosk_sale_item ia JOIN kiosk_sale sa ON sa.id = ia.kiosk_sale_id "
                + "JOIN locations la ON la.id = sa.kiosk_location_id WHERE ia.product_id = p.id AND " + realKioskSql("la", locs)
                + " AND sa.sale_date >= CURRENT_DATE - " + days + "))";
    }

    private static String realKioskSql(String alias, List<String> locs) {
        return alias + ".categoria = 'KIOSKO'" + (locs.isEmpty() ? "" : " AND UPPER(" + alias + ".code) NOT IN (" + sqlList(locs) + ")");
    }

    /** El nombre tiene alguna de las palabras (palabra completa, sin importar mayúsculas). */
    private static String brandMatchSql(List<String> words) {
        if (words.isEmpty()) {
            return "false";
        }
        return "(p.name ~* '\\y(" + String.join("|", words.stream().map(WaBotRuleService::regexWord).toList()) + ")\\y')";
    }

    private static String stripSql(List<String> words) {
        if (words.isEmpty()) {
            return "p.name";
        }
        return "TRIM(REGEXP_REPLACE(REGEXP_REPLACE(p.name, '\\y(" + String.join("|", words.stream().map(WaBotRuleService::regexWord).toList())
                + ")\\y', ' ', 'gi'), '\\s{2,}', ' ', 'g'))";
    }

    /** Palabra dentro de una expresión regular: los espacios valen por uno o más; el punto, literal. */
    static String regexWord(String word) {
        return word.replace(".", "\\.").replace(" ", "\\s+");
    }

    private void productsPreview(Map<String, Object> out, String activeSql, String matchSql, String newNameSql) {
        if (matchSql == null) {
            out.put("count", 0);
            out.put("products", List.of());
            out.put("message", "Completa las condiciones para ver qué productos toca.");
            return;
        }
        String where = " FROM product p LEFT JOIN product_category c ON c.id = p.category_id WHERE " + activeSql + " AND COALESCE("
                + matchSql + ", false)";
        Long count = jdbc.queryForObject("SELECT COUNT(*)" + where, Long.class);
        out.put("count", count == null ? 0 : count);
        out.put("products", jdbc.queryForList("SELECT p.code, p.name, c.name AS category, p.sale_price"
                + (newNameSql == null ? "" : ", " + newNameSql + " AS new_name") + where + " ORDER BY p.name LIMIT 60"));
    }

    private long offeredCount(Compiled c) {
        try {
            Long n = jdbc.queryForObject("SELECT COUNT(*) FROM product p WHERE " + c.active(), Long.class);
            return n == null ? 0 : n;
        } catch (Exception ex) {
            log.warn("WhatsApp: no se pudo contar lo que ofrece el bot: {}", ex.getMessage());
            return 0;
        }
    }

    // ------------------------------------------------------------------ validar

    private Rule parse(Map<String, Object> in) throws BusinessException {
        String kind = in.get("kind") == null ? "" : in.get("kind").toString().trim().toUpperCase(Locale.ROOT);
        if (!KINDS.contains(kind)) {
            throw new BusinessException("Tipo de regla no válido.");
        }
        String name = clean(in.get("name"), 120);
        if (name == null) {
            throw new BusinessException("Ponle un nombre a la regla.");
        }
        long id = in.get("id") instanceof Number n ? n.longValue() : 0L;
        int priority = in.get("priority") instanceof Number n ? Math.max(0, Math.min(999, n.intValue())) : 100;
        boolean active = !Boolean.FALSE.equals(in.get("active"));
        String value = clean(in.get("value"), MAX_VALUE);
        String keywords = clean(in.get("keywords"), 500);
        List<Condition> conditions = new ArrayList<>();
        if (NO_OFRECER.equals(kind) || COLORES.equals(kind)) {
            if (in.get("conditions") instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> m) {
                        String field = m.get("field") == null ? "" : m.get("field").toString().toUpperCase(Locale.ROOT);
                        String op = m.get("op") == null ? "" : m.get("op").toString().toUpperCase(Locale.ROOT);
                        String v = clean(m.get("value"), 500);
                        if (!FIELDS.containsKey(field) || !FIELDS.get(field).contains(op)) {
                            throw new BusinessException("Condición no válida: " + field + " " + op + ".");
                        }
                        if (v == null || words(v, true).isEmpty()) {
                            throw new BusinessException("A la condición «" + field + "» le falta el valor.");
                        }
                        if (("PRECIO".equals(field) || "SIN_VENTAS_DIAS".equals(field) || "SIN_MOVIMIENTO_DIAS".equals(op))
                                && decimal(words(v, true).get(0)) == null) {
                            throw new BusinessException("La condición «" + field + "» necesita un número.");
                        }
                        conditions.add(new Condition(field, op, v));
                    }
                }
            }
            if (conditions.isEmpty()) {
                throw new BusinessException("Agrega al menos una condición.");
            }
            if (conditions.size() > MAX_CONDITIONS) {
                throw new BusinessException("Máximo " + MAX_CONDITIONS + " condiciones por regla.");
            }
        }
        switch (kind) {
            case MARCA, QUITAR_PALABRA, NO_ES_MARCA, UBICACION_NO_CUENTA -> {
                if (value == null || words(value, true).isEmpty()) {
                    throw new BusinessException("Escribe al menos una palabra (separadas por coma).");
                }
                if (!UBICACION_NO_CUENTA.equals(kind) && words(value, true).stream().anyMatch(w -> w.length() < 2)) {
                    throw new BusinessException("Cada palabra necesita al menos 2 letras.");
                }
            }
            case COLORES -> {
                if (value == null || words(value, false).isEmpty()) {
                    throw new BusinessException("Escribe los colores que se fabrican (separados por coma).");
                }
            }
            case PASAR_ASESORA -> {
                if (keywords == null || words(keywords, false).isEmpty()) {
                    throw new BusinessException("Escribe las palabras del cliente que pasan el chat a un asesor.");
                }
            }
            case INSTRUCCION -> {
                if (value == null) {
                    throw new BusinessException("Escribe la instrucción para el bot.");
                }
            }
            default -> {
            }
        }
        if (!PASAR_ASESORA.equals(kind) && !INSTRUCCION.equals(kind)) {
            keywords = null;
        }
        if (NO_OFRECER.equals(kind)) {
            value = null;
        }
        return new Rule(id, kind, name, conditions, value, keywords, priority, active);
    }

    // ------------------------------------------------------------------ ayudas

    /** Reglas de fábrica (las mismas que carga el script 01), por si la tabla aún no existe. */
    private static List<Rule> defaults() {
        return List.of(
                new Rule(-1, MARCA, "Marcas de terceros", List.of(), "TOMMY HILFIGER, HILFIGER, TOMMY, LACOSTE, LEVIS, NAUTICA, "
                        + "TIMBERLAND, ABERCROMBIE, CALVIN KLEIN, RALPH LAUREN, GUESS", null, 100, true),
                new Rule(-2, NO_ES_MARCA, "Condiciones del stock que no son marca", List.of(),
                        "NUEVO, VIEJO, NINO, NIÑO, DAMA, SINTETICO", null, 100, true),
                new Rule(-3, NO_OFRECER, "Cinchos Z-", List.of(new Condition("CODIGO", "EMPIEZA", "Z-")), null, null, 100, true),
                new Rule(-4, NO_OFRECER, "Solo de Entrecueros", List.of(new Condition("ENTRECUEROS", "SIN_MOVIMIENTO_DIAS", "365")),
                        null, null, 100, true),
                new Rule(-5, UBICACION_NO_CUENTA, "Prueba y Entrecueros", List.of(), "TST, ETRC", null, 100, true),
                new Rule(-6, COLORES, "Cinchos reversibles", List.of(new Condition("TIPO_CINCHO", "ES", "REVERSIBLE")),
                        "Negro/Café, Negro/Gena, Café/Gena", null, 10, true),
                new Rule(-7, COLORES, "Cinchos", List.of(new Condition("CINCHO", "ES", "SI")), "Negro, Café, Gena", null, 20, true));
    }

    private Map<String, Object> withConditions(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>(row);
        out.put("conditions", conditions(row.get("conditions")));
        return out;
    }

    private List<Condition> conditions(Object raw) {
        if (raw == null || raw.toString().isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(raw.toString(), new TypeReference<List<Condition>>() {
            });
        } catch (Exception ex) {
            log.warn("WhatsApp: condiciones de regla ilegibles: {}", ex.getMessage());
            return List.of();
        }
    }

    private String toJson(List<Condition> conditions) throws BusinessException {
        try {
            return objectMapper.writeValueAsString(conditions);
        } catch (Exception ex) {
            throw new BusinessException("No se pudieron guardar las condiciones.");
        }
    }

    /**
     * Lista separada por coma o salto de línea. Solo letras, números, espacio y . / _ - (los valores van dentro de SQL y
     * de expresiones regulares; cualquier otro carácter se descarta).
     */
    static List<String> words(String raw, boolean upper) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (String part : raw.split("[,\\n]")) {
            String v = part.trim().replaceAll("\\s+", " ").replaceAll("[^\\p{L}\\p{N} ./_-]", "").trim();
            if (!v.isEmpty() && v.length() <= 60) {
                out.add(upper ? v.toUpperCase(Locale.ROOT) : v);
            }
        }
        return out;
    }

    /** ¿El texto del cliente menciona alguna de las palabras clave? (sin tildes ni mayúsculas, palabra completa). */
    static boolean matchesKeywords(String keywords, String text) {
        if (keywords == null || text == null || text.isBlank()) {
            return false;
        }
        String t = " " + plain(text).replaceAll("[^a-z0-9ñ]+", " ") + " ";
        for (String raw : keywords.split("[,\\n]")) {
            String k = plain(raw).replaceAll("[^a-z0-9ñ]+", " ").trim();
            if (!k.isEmpty() && Pattern.compile(" " + Pattern.quote(k) + " ").matcher(t).find()) {
                return true;
            }
        }
        return false;
    }

    /** «Café/Gena» → «cafe/gena»: minúsculas sin tildes (igual que NORM en SQL), sin comillas. */
    static String plain(String text) {
        if (text == null) {
            return "";
        }
        return Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .replace("'", "");
    }

    private static String anyOf(List<String> values, java.util.function.Function<String, String> part) {
        return values.size() == 1 ? part.apply(values.get(0))
                : "(" + String.join(" OR ", values.stream().map(part).toList()) + ")";
    }

    private static String sqlList(List<String> values) {
        return String.join(", ", values.stream().map(v -> "'" + v.replace("'", "''") + "'").toList());
    }

    private static String likeEscape(String v) {
        return v.replace("'", "''").replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static Integer number(String v) {
        if (v == null) {
            return null;
        }
        try {
            return Integer.parseInt(v.replaceAll("[^0-9]", ""));
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** «Q 350.50» → 350.50; NULL si no hay número. */
    private static java.math.BigDecimal decimal(String v) {
        if (v == null) {
            return null;
        }
        String digits = v.replace(",", "").replaceAll("[^0-9.]", "");
        try {
            return digits.isEmpty() ? null : new java.math.BigDecimal(digits);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static int days(String v, int fallback) {
        Integer n = number(v);
        return n == null ? fallback : Math.max(1, Math.min(3650, n));
    }

    private static String clean(Object value, int max) {
        if (value == null) {
            return null;
        }
        String s = value.toString().trim();
        if (s.isEmpty()) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) : s;
    }
}
