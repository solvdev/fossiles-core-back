package com.fossiles.fossilescorebackend.application.service.whatsapp;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Código de cliente (FOS-7K3P): <b>uno por celular</b>. La primera venta con ese celular lo crea y las siguientes lo
 * reutilizan (wa_contact.customer_code); todas sus garantías llevan el mismo código.
 * <ul>
 *   <li>Descuentos programados (wa_code_discount): valen entre dos fechas, para todos los códigos o solo para los
 *       clientes elegidos.</li>
 *   <li>Reclamar garantía: se busca la venta por código, celular o número de venta.</li>
 *   <li>Descuento en la siguiente compra: reglas en wa_setting (CODE_*). <b>Solo vale con el mismo celular</b> de la
 *       venta original (decisión de Fossiles: no se comparte).</li>
 *   <li>Cada uso queda en wa_code_redemption ligado a la venta original: así se mide el remarketing.</li>
 * </ul>
 * Si las tablas wa_* no existen, nada se aplica y el POS sigue igual.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaCustomerCodeService {

    public static final String CH_KIOSCO = "KIOSCO";
    public static final String CH_ONLINE = "EN_LINEA";

    /** Sin O/0 ni I/1: se dictan por teléfono sin confusión. */
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final JdbcTemplate jdbc;
    private final WaSettingsService settings;
    private final WaStore store;
    private final WaWarrantyClaimService claims;

    /**
     * Resultado de revisar un código para una compra.
     * applies = se aplica el descuento; blocking = el código no sirve (la venta no debe seguir con él).
     */
    public record Quote(boolean applies, boolean blocking, String code, BigDecimal discount, String message,
                        Long warrantyId, Long contactId, String customerName, String reason, Long discountId) {
        public Quote(boolean applies, boolean blocking, String code, BigDecimal discount, String message,
                     Long warrantyId, Long contactId, String customerName) {
            this(applies, blocking, code, discount, message, warrantyId, contactId, customerName, null, null);
        }

        public Quote(boolean applies, boolean blocking, String code, BigDecimal discount, String message,
                     Long warrantyId, Long contactId, String customerName, String reason) {
            this(applies, blocking, code, discount, message, warrantyId, contactId, customerName, reason, null);
        }

        static Quote rejected(String code, String message) {
            return new Quote(false, true, code, BigDecimal.ZERO, message, null, null, null);
        }
    }

    // ------------------------------------------------------------------ generar

    /** Código nuevo y único (PREFIJO-XXXX; si se llenara, usa 6 caracteres). */
    public String newCode() {
        String prefix = settings.get(WaSettingsService.CODE_PREFIX).trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
        if (prefix.isEmpty()) {
            prefix = "FOS";
        }
        for (int attempt = 0; attempt < 40; attempt++) {
            String candidate = prefix + "-" + random(attempt < 20 ? 4 : 6);
            Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM wa_warranty WHERE code = ?", Integer.class, candidate);
            if ((n == null || n == 0) && uniqueReady()) {
                n = jdbc.queryForObject("SELECT COUNT(*) FROM wa_contact WHERE customer_code = ?", Integer.class, candidate);
            }
            if (n == null || n == 0) {
                return candidate;
            }
        }
        return prefix + "-" + random(8);
    }

    private volatile boolean uniqueReadyCache;

    /** ¿Ya se corrió el script 05 (código por cliente + descuentos programados)? Sin él todo sigue como antes. */
    public boolean uniqueReady() {
        if (uniqueReadyCache) {
            return true;
        }
        try {
            Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE "
                    + "(table_name = 'wa_contact' AND column_name = 'customer_code') "
                    + "OR (table_name = 'wa_code_discount' AND column_name = 'id') "
                    + "OR (table_name = 'wa_code_redemption' AND column_name = 'discount_id')", Integer.class);
            uniqueReadyCache = n != null && n >= 3;
        } catch (Exception ex) {
            return false;
        }
        return uniqueReadyCache;
    }

    /**
     * Código del cliente: el que ya tiene o, si es su primera compra, uno nuevo que se le queda para siempre.
     * El mismo celular nunca recibe un código distinto.
     */
    public String codeForContact(long contactId) {
        if (!uniqueReady()) {
            return newCode();
        }
        for (int attempt = 0; attempt < 3; attempt++) {
            List<String> rows = jdbc.queryForList("SELECT customer_code FROM wa_contact WHERE id = ?", String.class, contactId);
            if (!rows.isEmpty() && rows.get(0) != null && !rows.get(0).isBlank()) {
                return rows.get(0);
            }
            try {
                // Solo si sigue sin código: dos ventas a la vez del mismo cliente terminan con el mismo.
                jdbc.update("UPDATE wa_contact SET customer_code = ? WHERE id = ? AND customer_code IS NULL", newCode(), contactId);
            } catch (org.springframework.dao.DuplicateKeyException ex) {
                // otro cliente tomó ese código en el mismo instante: se intenta con otro
            }
        }
        List<String> rows = jdbc.queryForList("SELECT customer_code FROM wa_contact WHERE id = ?", String.class, contactId);
        return !rows.isEmpty() && rows.get(0) != null ? rows.get(0) : newCode();
    }

    private static String random(int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }

    /** «fos 7k3p», «FOS7K3P» o «7K3P» → letras y números en mayúscula para comparar sin guion. */
    static String normalize(String code) {
        return code == null ? "" : code.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
    }

    private static String last8(String phone) {
        String digits = phone == null ? "" : phone.replaceAll("\\D", "");
        return digits.length() < 8 ? null : digits.substring(digits.length() - 8);
    }

    // ------------------------------------------------------------------ reglas

    public boolean enabled() {
        return settings.getBool(WaSettingsService.CODE_DISCOUNT_ENABLED) && settings.tablesReady();
    }

    public boolean combinesWithPromos() {
        return settings.getBool(WaSettingsService.CODE_COMBINES_PROMOS);
    }

    /** Texto corto del beneficio: «10 % de descuento» o «Q 50.00 de descuento». */
    public String benefitText() {
        BigDecimal value = decimal(WaSettingsService.CODE_DISCOUNT_VALUE);
        if ("AMOUNT".equalsIgnoreCase(settings.get(WaSettingsService.CODE_DISCOUNT_TYPE).trim())) {
            return "Q " + value.setScale(2, RoundingMode.HALF_UP).toPlainString() + " de descuento";
        }
        return value.stripTrailingZeros().toPlainString() + " % de descuento";
    }

    public Map<String, Object> rules() {
        return rules(null, false);
    }

    /** Reglas para el POS de un kiosco: fuera de los kioscos habilitados el cobro queda como antes de WhatsApp. */
    public Map<String, Object> rules(Long kioskLocationId) {
        return rules(kioskLocationId, true);
    }

    private Map<String, Object> rules(Long kioskLocationId, boolean forKiosk) {
        Map<String, Object> r = new LinkedHashMap<>();
        // Qué muestra el POS: sin tablas o con el envío apagado, el cobro queda como antes de WhatsApp.
        boolean active = settings.tablesReady() && !"OFF".equals(settings.sendMode())
                && (!forKiosk || settings.kioskAllowed(kioskLocationId));
        r.put("active", active);
        r.put("invoiceActive", active && settings.getBool(WaSettingsService.INVOICE_ENABLED));
        r.put("offersActive", active && settings.getBool(WaSettingsService.CROSS_SELL_ENABLED));
        r.put("warrantyMonths", settings.getInt(WaSettingsService.WARRANTY_MONTHS, 3));
        boolean scheduled = hasScheduledToday();
        // Para el POS «enabled» = hoy algún código puede dar descuento (regla general o un descuento programado).
        r.put("enabled", settings.getBool(WaSettingsService.CODE_DISCOUNT_ENABLED) || scheduled);
        r.put("generalEnabled", settings.getBool(WaSettingsService.CODE_DISCOUNT_ENABLED));
        r.put("scheduledActive", scheduled);
        r.put("uniqueCode", uniqueReady());
        r.put("type", settings.get(WaSettingsService.CODE_DISCOUNT_TYPE));
        r.put("value", decimal(WaSettingsService.CODE_DISCOUNT_VALUE));
        r.put("minPurchase", decimal(WaSettingsService.CODE_MIN_PURCHASE));
        r.put("validDays", settings.getInt(WaSettingsService.CODE_VALID_DAYS, 90));
        r.put("maxUses", settings.getInt(WaSettingsService.CODE_MAX_USES, 1));
        r.put("combinesWithPromos", combinesWithPromos());
        r.put("benefit", benefitText());
        r.put("birthdayEnabled", birthdayEnabled());
        r.put("birthdayBenefit", birthdayBenefitText());
        r.put("birthdayDaysBefore", Math.max(0, settings.getInt(WaSettingsService.BIRTHDAY_DAYS_BEFORE, 0)));
        r.put("birthdayDaysAfter", Math.max(0, settings.getInt(WaSettingsService.BIRTHDAY_DAYS_AFTER, 7)));
        return r;
    }

    // ------------------------------------------------------------------ revisar y aplicar

    /**
     * Revisa el código para una compra en {@code channel}.
     *
     * @param phone        celular que dio el cliente en esta compra (tiene que ser el mismo de la venta original)
     * @param eligibleBase monto sobre el que se calcula el descuento (sin líneas de precio final ni complementos)
     * @param purchaseBase monto de la compra para la compra mínima
     * @param lock         true al cobrar: bloquea la garantía para que dos ventas a la vez no gasten el mismo uso
     */
    public Quote quote(String rawCode, String phone, String channel, BigDecimal eligibleBase, BigDecimal purchaseBase,
                       boolean lock) {
        String code = rawCode == null ? "" : rawCode.trim().toUpperCase(Locale.ROOT);
        if (!settings.tablesReady()) {
            return Quote.rejected(code, "Los códigos de cliente no están activos en este sistema.");
        }
        boolean codeOn = settings.getBool(WaSettingsService.CODE_DISCOUNT_ENABLED);
        boolean scheduledOn = hasScheduledToday();
        if (!codeOn && !birthdayEnabled() && !scheduledOn) {
            return Quote.rejected(code, "Hoy no hay descuentos con código de cliente (Marketing > WhatsApp > Kioscos).");
        }
        if (!CH_KIOSCO.equals(channel)) {
            return Quote.rejected(code, "Por ahora el código solo se aplica en kioscos.");
        }
        Map<String, Object> w = findByCode(code, lock);
        if (w == null) {
            return Quote.rejected(code, "No existe el código " + code + ".");
        }
        String realCode = (String) w.get("code");
        String customer = (String) w.get("customer_name");
        Long warrantyId = ((Number) w.get("id")).longValue();
        Long contactId = w.get("contact_id") instanceof Number n ? n.longValue() : null;
        String owner = last8((String) (w.get("owner_phone") != null ? w.get("owner_phone") : w.get("phone")));
        String given = last8(phone);
        if (given == null) {
            return Quote.rejected(realCode, "Ingresa el celular del cliente: el código solo vale con el mismo celular de su compra.");
        }
        if (owner == null || !owner.equals(given)) {
            return Quote.rejected(realCode, "El código " + realCode + " es de otro celular. Solo lo puede usar quien hizo la compra.");
        }
        String status = String.valueOf(w.get("status"));
        if ("ANULADA".equals(status)) {
            return Quote.rejected(realCode, "La venta de ese código se anuló.");
        }
        if (!"ACTIVA".equals(status)) {
            return Quote.rejected(realCode, "El código todavía no está activo (falta certificar la factura de esa venta).");
        }
        return bestQuote(w, realCode, warrantyId, contactId, customer, eligibleBase, purchaseBase, codeOn, scheduledOn);
    }

    /** El mejor descuento que hoy da un código ya validado (cumpleaños, programado o la regla general). */
    private Quote bestQuote(Map<String, Object> w, String realCode, Long warrantyId, Long contactId, String customer,
                            BigDecimal eligibleBase, BigDecimal purchaseBase, boolean codeOn, boolean scheduledOn) {
        BigDecimal eligible = eligibleBase == null ? BigDecimal.ZERO : eligibleBase.max(BigDecimal.ZERO);
        // Cumpleaños: vale con cualquier código del cliente aunque ya esté usado o vencido, una vez al año.
        Quote birthday = birthdayQuote(realCode, warrantyId, contactId, customer, eligible);
        Quote scheduled = scheduledOn
                ? scheduledQuote(realCode, warrantyId, contactId, customer, eligible, purchaseBase) : null;
        Quote normal = codeOn
                ? normalQuote(w, realCode, warrantyId, contactId, customer, eligible, purchaseBase)
                : scheduled != null && !scheduled.applies() ? scheduled
                : Quote.rejected(realCode, birthdayEnabled() ? birthdayRejection(contactId)
                        : "Hoy no hay un descuento programado para el código " + realCode + ".");
        // Gana el que dé más descuento al cliente: cumpleaños, programado o la regla general.
        Quote best = normal;
        for (Quote q : new Quote[]{scheduled, birthday}) {
            if (q != null && q.applies() && (!best.applies() || q.discount().compareTo(best.discount()) >= 0)) {
                best = q;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ venta en línea (chat y página web)

    /** Uso registrado sin descuento: solo para medir que el cliente compró con su código. No gasta ningún uso. */
    public static final String REASON_TRACKED = "REGISTRO";

    /**
     * Código en una venta en línea. known = el código existe y es de ese celular; aunque hoy no dé descuento se registra
     * con la venta, para saber que la compra vino de un cliente de remarketing.
     */
    public record OnlineQuote(boolean known, Quote quote) {
    }

    /** Igual que {@link #quote}, para venta en línea: un código válido sin descuento vigente no se rechaza. */
    public OnlineQuote quoteOnline(String rawCode, String phone, BigDecimal eligibleBase, BigDecimal purchaseBase, boolean lock) {
        String code = rawCode == null ? "" : rawCode.trim().toUpperCase(Locale.ROOT);
        if (!settings.tablesReady()) {
            return new OnlineQuote(false, Quote.rejected(code, "Los códigos de cliente no están activos en este sistema."));
        }
        Map<String, Object> w = findByCode(code, lock);
        if (w == null) {
            return new OnlineQuote(false, Quote.rejected(code, "No existe el código " + code + "."));
        }
        String realCode = (String) w.get("code");
        String owner = last8((String) (w.get("owner_phone") != null ? w.get("owner_phone") : w.get("phone")));
        String given = last8(phone);
        if (given == null) {
            return new OnlineQuote(false, Quote.rejected(realCode, "Falta el celular del cliente para revisar el código."));
        }
        if (!given.equals(owner)) {
            return new OnlineQuote(false, Quote.rejected(realCode,
                    "El código " + realCode + " es de otro celular. Solo lo puede usar quien hizo la compra."));
        }
        Long warrantyId = ((Number) w.get("id")).longValue();
        Long contactId = w.get("contact_id") instanceof Number n ? n.longValue() : null;
        String customer = (String) w.get("customer_name");
        Quote best = !"ACTIVA".equals(String.valueOf(w.get("status")))
                ? Quote.rejected(realCode, "La compra de ese código no tiene garantía activa.")
                : bestQuote(w, realCode, warrantyId, contactId, customer, eligibleBase, purchaseBase,
                        settings.getBool(WaSettingsService.CODE_DISCOUNT_ENABLED), hasScheduledToday());
        return new OnlineQuote(true, best.applies() ? best
                : new Quote(false, false, realCode, BigDecimal.ZERO, best.message(), warrantyId, contactId, customer));
    }

    /**
     * Deja el código ligado a la venta en línea: con descuento gasta el uso que corresponda; sin descuento queda como
     * REGISTRO. Una venta solo lleva un código (repetir la llamada no duplica).
     */
    public void registerOnline(OnlineQuote online, long saleId, String saleNumber, BigDecimal saleTotal, BigDecimal discount,
                               Long userId) {
        if (online == null || !online.known() || online.quote().warrantyId() == null) {
            return;
        }
        Integer already = jdbc.queryForObject("SELECT COUNT(*) FROM wa_code_redemption WHERE channel = ? AND sale_id = ? "
                + "AND reverted_at IS NULL", Integer.class, CH_ONLINE, saleId);
        if (already != null && already > 0) {
            return;
        }
        Quote q = online.quote();
        BigDecimal given = discount == null ? BigDecimal.ZERO : discount.max(BigDecimal.ZERO);
        if (q.applies() && given.signum() > 0) {
            redeem(q, CH_ONLINE, saleId, saleNumber, saleTotal, given, userId);
            return;
        }
        redeem(new Quote(true, false, q.code(), given, q.message(), q.warrantyId(), q.contactId(), q.customerName(),
                REASON_TRACKED), CH_ONLINE, saleId, saleNumber, saleTotal, given, userId);
    }

    // ------------------------------------------------------------------ descuentos programados

    public static final String REASON_SCHEDULED = "PROG";

    /** ¿Hay algún descuento programado vigente hoy? */
    public boolean hasScheduledToday() {
        if (!settings.tablesReady() || !uniqueReady()) {
            return false;
        }
        LocalDate today = com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime.today();
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM wa_code_discount WHERE active AND starts_on <= ? AND ends_on >= ?",
                Integer.class, today, today);
        return n != null && n > 0;
    }

    /** Descuentos programados que hoy le tocan a este cliente (por ser para todos o por estar en la lista). */
    public List<Map<String, Object>> scheduledFor(Long contactId) {
        if (contactId == null || !settings.tablesReady() || !uniqueReady()) {
            return List.of();
        }
        LocalDate today = com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime.today();
        return jdbc.queryForList("SELECT d.*, (SELECT COUNT(*) FROM wa_code_redemption r WHERE r.discount_id = d.id "
                        + "AND r.contact_id = ? AND r.reverted_at IS NULL) AS used "
                        + "FROM wa_code_discount d WHERE d.active AND d.starts_on <= ? AND d.ends_on >= ? "
                        + "AND (d.applies_to = 'ALL' OR EXISTS (SELECT 1 FROM wa_code_discount_target t "
                        + "WHERE t.discount_id = d.id AND t.contact_id = ?)) ORDER BY d.id",
                contactId, today, today, contactId);
    }

    static String benefitOf(Map<String, Object> d) {
        BigDecimal value = (BigDecimal) d.get("discount_value");
        return "AMOUNT".equals(d.get("discount_type"))
                ? "Q " + value.setScale(2, RoundingMode.HALF_UP).toPlainString() + " de descuento"
                : value.stripTrailingZeros().toPlainString() + " % de descuento";
    }

    /** El mejor descuento programado para esta compra; si ninguno aplica, el motivo; null si al cliente no le toca ninguno. */
    private Quote scheduledQuote(String code, Long warrantyId, Long contactId, String customer, BigDecimal base,
                                 BigDecimal purchaseBase) {
        List<Map<String, Object>> rows = scheduledFor(contactId);
        if (rows.isEmpty()) {
            return null;
        }
        BigDecimal purchase = purchaseBase == null ? BigDecimal.ZERO : purchaseBase;
        Quote best = null;
        String why = null;
        for (Map<String, Object> d : rows) {
            String name = String.valueOf(d.get("name"));
            int maxUses = ((Number) d.get("max_uses_per_customer")).intValue();
            int used = ((Number) d.get("used")).intValue();
            BigDecimal min = (BigDecimal) d.get("min_purchase");
            if (maxUses > 0 && used >= maxUses) {
                why = "El cliente ya usó el descuento «" + name + "».";
                continue;
            }
            if (min != null && min.signum() > 0 && purchase.compareTo(min) < 0) {
                why = "«" + name + "» pide una compra mínima de Q " + min.setScale(2, RoundingMode.HALF_UP) + ".";
                continue;
            }
            BigDecimal value = (BigDecimal) d.get("discount_value");
            BigDecimal discount = ("AMOUNT".equals(d.get("discount_type")) ? value
                    : base.multiply(value.min(HUNDRED)).divide(HUNDRED, 2, RoundingMode.HALF_UP))
                    .min(base).setScale(2, RoundingMode.HALF_UP);
            if (discount.signum() <= 0) {
                why = "Ningún producto de esta compra acepta descuento.";
                continue;
            }
            if (best == null || discount.compareTo(best.discount()) > 0) {
                best = new Quote(true, false, code, discount, name + ": " + benefitOf(d) + " con el código " + code
                        + " (hasta el " + d.get("ends_on") + ").", warrantyId, contactId, customer, REASON_SCHEDULED,
                        ((Number) d.get("id")).longValue());
            }
        }
        return best != null ? best : Quote.rejected(code, why);
    }

    /** Lista para Marketing, con cuántos clientes tiene asignados y cuántas veces se cobró. */
    public List<Map<String, Object>> listScheduled() {
        if (!settings.tablesReady() || !uniqueReady()) {
            return List.of();
        }
        LocalDate today = com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime.today();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT d.*, "
                + "(SELECT COUNT(*) FROM wa_code_discount_target t WHERE t.discount_id = d.id) AS targets, "
                + "(SELECT COUNT(*) FROM wa_code_redemption r WHERE r.discount_id = d.id AND r.reverted_at IS NULL) AS uses, "
                + "(SELECT COALESCE(SUM(r.discount_amount), 0) FROM wa_code_redemption r WHERE r.discount_id = d.id "
                + "   AND r.reverted_at IS NULL) AS discount_total, "
                + "(SELECT COALESCE(SUM(r.sale_total), 0) FROM wa_code_redemption r WHERE r.discount_id = d.id "
                + "   AND r.reverted_at IS NULL) AS sales_total "
                + "FROM wa_code_discount d ORDER BY d.ends_on DESC, d.id DESC");
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> d : rows) {
            Map<String, Object> r = new LinkedHashMap<>(d);
            LocalDate from = ((java.sql.Date) d.get("starts_on")).toLocalDate();
            LocalDate to = ((java.sql.Date) d.get("ends_on")).toLocalDate();
            r.put("starts_on", from.toString());
            r.put("ends_on", to.toString());
            r.put("state", !Boolean.TRUE.equals(d.get("active")) ? "APAGADO"
                    : today.isBefore(from) ? "PROGRAMADO" : today.isAfter(to) ? "VENCIDO" : "VIGENTE");
            r.put("benefit", benefitOf(d));
            if ("CODES".equals(d.get("applies_to"))) {
                r.put("codes", jdbc.queryForList("SELECT c.customer_code AS code, c.name, c.phone FROM wa_code_discount_target t "
                        + "JOIN wa_contact c ON c.id = t.contact_id WHERE t.discount_id = ? ORDER BY c.customer_code",
                        d.get("id")));
            }
            out.add(r);
        }
        return out;
    }

    /**
     * Crea o edita un descuento programado. «codes» = códigos o celulares separados por coma, espacio o salto de línea.
     * Devuelve la lista al día y, en «notFound», lo que no se reconoció como cliente.
     */
    @org.springframework.transaction.annotation.Transactional
    public Map<String, Object> saveScheduled(Long id, Map<String, Object> body, Long userId) throws com.fossiles.fossilescorebackend.application.exception.BusinessException {
        if (!settings.tablesReady() || !uniqueReady()) {
            throw new com.fossiles.fossilescorebackend.application.exception.BusinessException("Falta correr el script 05 (código único y descuentos programados) en la base de datos.");
        }
        String name = text(body.get("name"));
        if (name.isEmpty()) {
            throw new com.fossiles.fossilescorebackend.application.exception.BusinessException("Ponle un nombre al descuento.");
        }
        if (name.length() > 120) {
            name = name.substring(0, 120);
        }
        String type = "AMOUNT".equalsIgnoreCase(text(body.get("discountType"))) ? "AMOUNT" : "PERCENT";
        BigDecimal value = number(body.get("discountValue"));
        if (value.signum() <= 0 || ("PERCENT".equals(type) && value.compareTo(HUNDRED) > 0)) {
            throw new com.fossiles.fossilescorebackend.application.exception.BusinessException("PERCENT".equals(type) ? "El porcentaje debe estar entre 1 y 100." : "El monto debe ser mayor que cero.");
        }
        LocalDate from;
        LocalDate to;
        try {
            from = LocalDate.parse(text(body.get("startsOn")));
            to = LocalDate.parse(text(body.get("endsOn")));
        } catch (Exception ex) {
            throw new com.fossiles.fossilescorebackend.application.exception.BusinessException("Elige desde qué día y hasta qué día vale.");
        }
        if (to.isBefore(from)) {
            throw new com.fossiles.fossilescorebackend.application.exception.BusinessException("La fecha final no puede ser antes de la inicial.");
        }
        boolean all = "ALL".equalsIgnoreCase(text(body.get("appliesTo")));
        BigDecimal min = number(body.get("minPurchase"));
        int maxUses = Math.max(0, number(body.get("maxUsesPerCustomer") == null ? 1 : body.get("maxUsesPerCustomer")).intValue());
        boolean active = !Boolean.FALSE.equals(body.get("active"));

        List<Long> contacts = new ArrayList<>();
        List<String> notFound = new ArrayList<>();
        if (!all) {
            for (String token : text(body.get("codes")).split("[,;\\s]+")) {
                if (token.isBlank()) {
                    continue;
                }
                Long contactId = contactOf(token);
                if (contactId == null) {
                    notFound.add(token);
                } else if (!contacts.contains(contactId)) {
                    contacts.add(contactId);
                }
            }
            if (contacts.isEmpty()) {
                throw new com.fossiles.fossilescorebackend.application.exception.BusinessException(notFound.isEmpty()
                        ? "Escribe los códigos de los clientes o elige «Todos los códigos»."
                        : "No se reconoció ningún código: " + String.join(", ", notFound) + ".");
            }
        }
        Timestamp now = Timestamp.valueOf(LocalDateTime.now());
        long discountId;
        if (id == null) {
            discountId = jdbc.queryForObject("INSERT INTO wa_code_discount (name, discount_type, discount_value, starts_on, "
                            + "ends_on, min_purchase, max_uses_per_customer, applies_to, active, created_by, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) RETURNING id", Long.class,
                    name, type, value, from, to, min, maxUses, all ? "ALL" : "CODES", active, userId, now, now);
        } else {
            discountId = id;
            int n = jdbc.update("UPDATE wa_code_discount SET name = ?, discount_type = ?, discount_value = ?, starts_on = ?, "
                            + "ends_on = ?, min_purchase = ?, max_uses_per_customer = ?, applies_to = ?, active = ?, updated_at = ? "
                            + "WHERE id = ?", name, type, value, from, to, min, maxUses, all ? "ALL" : "CODES", active, now, id);
            if (n == 0) {
                throw new com.fossiles.fossilescorebackend.application.exception.BusinessException("Ese descuento ya no existe.");
            }
            jdbc.update("DELETE FROM wa_code_discount_target WHERE discount_id = ?", id);
        }
        for (Long contactId : contacts) {
            jdbc.update("INSERT INTO wa_code_discount_target (discount_id, contact_id) VALUES (?, ?)", discountId, contactId);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("discounts", listScheduled());
        out.put("notFound", notFound);
        return out;
    }

    /** Con usos ya cobrados no se borra (se perdería la medición): se apaga. */
    @org.springframework.transaction.annotation.Transactional
    public List<Map<String, Object>> deleteScheduled(long id) {
        if (!settings.tablesReady() || !uniqueReady()) {
            return List.of();
        }
        Integer uses = jdbc.queryForObject("SELECT COUNT(*) FROM wa_code_redemption WHERE discount_id = ?", Integer.class, id);
        if (uses != null && uses > 0) {
            jdbc.update("UPDATE wa_code_discount SET active = FALSE, updated_at = ? WHERE id = ?",
                    Timestamp.valueOf(LocalDateTime.now()), id);
        } else {
            jdbc.update("DELETE FROM wa_code_discount WHERE id = ?", id);
        }
        return listScheduled();
    }

    /** Cliente a partir de su código (con o sin guion, o el de una venta vieja) o de su celular. */
    private Long contactOf(String token) {
        String norm = normalize(token);
        if (norm.length() >= 4) {
            List<Long> ids = jdbc.queryForList("SELECT id FROM wa_contact WHERE REPLACE(UPPER(customer_code), '-', '') = ?",
                    Long.class, norm);
            if (ids.isEmpty()) {
                ids = jdbc.queryForList("SELECT contact_id FROM wa_warranty WHERE REPLACE(UPPER(code), '-', '') = ? "
                        + "AND contact_id IS NOT NULL LIMIT 1", Long.class, norm);
            }
            if (!ids.isEmpty()) {
                return ids.get(0);
            }
        }
        String phone8 = norm.matches("\\d{8,}") ? last8(norm) : null;
        if (phone8 != null) {
            List<Long> ids = jdbc.queryForList("SELECT id FROM wa_contact WHERE RIGHT(phone, 8) = ? AND customer_code IS NOT NULL "
                    + "ORDER BY id LIMIT 1", Long.class, phone8);
            if (!ids.isEmpty()) {
                return ids.get(0);
            }
        }
        return null;
    }

    private static String text(Object o) {
        return o == null ? "" : o.toString().trim();
    }

    private static BigDecimal number(Object o) {
        try {
            String raw = text(o).replace(",", ".");
            return raw.isEmpty() ? BigDecimal.ZERO : new BigDecimal(raw).max(BigDecimal.ZERO);
        } catch (NumberFormatException ex) {
            return BigDecimal.ZERO;
        }
    }

    // ------------------------------------------------------------------ cliente por celular (autollenado del cobro)

    /**
     * Lo que ya se sabe del cliente con ese celular, para que el cobro se llene solo: su código, nombre, sexo,
     * cumpleaños, el NIT de su última factura y los descuentos que hoy tiene su código.
     */
    public Map<String, Object> customerByPhone(String rawPhone) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("found", false);
        String phone8 = last8(rawPhone);
        if (phone8 == null || !settings.tablesReady()) {
            return out;
        }
        boolean unique = uniqueReady();
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, name, gender, birth_day, birth_month"
                + (unique ? ", customer_code" : "") + " FROM wa_contact WHERE RIGHT(phone, 8) = ? "
                + "AND COALESCE(platform, 'WHATSAPP') = 'WHATSAPP' ORDER BY id LIMIT 1", phone8);
        if (rows.isEmpty()) {
            return out;
        }
        Map<String, Object> c = rows.get(0);
        long contactId = ((Number) c.get("id")).longValue();
        String code = unique ? (String) c.get("customer_code") : null;
        if (code == null) {
            List<String> codes = jdbc.queryForList("SELECT code FROM wa_warranty WHERE contact_id = ? AND code IS NOT NULL "
                    + "ORDER BY id LIMIT 1", String.class, contactId);
            code = codes.isEmpty() ? null : codes.get(0);
        }
        if (code == null) {
            return out; // escribió por WhatsApp pero nunca ha comprado en kiosco: no hay nada que llenar
        }
        out.put("found", true);
        out.put("code", code);
        out.put("name", c.get("name"));
        out.put("gender", c.get("gender"));
        out.put("birthDay", c.get("birth_day"));
        out.put("birthMonth", c.get("birth_month"));
        out.put("birthYear", store.birthYear(contactId));
        Map<String, Object> stats = jdbc.queryForMap("SELECT COUNT(*) AS n, MAX(starts_on) AS last_on FROM wa_warranty "
                + "WHERE contact_id = ? AND status <> 'ANULADA'", contactId);
        out.put("purchases", stats.get("n"));
        out.put("lastPurchase", stats.get("last_on") == null ? null : stats.get("last_on").toString());
        // NIT y nombre de su última factura con NIT (si siempre fue CF, la factura sigue como CF).
        List<Map<String, Object>> invoices = jdbc.queryForList("SELECT s.customer_tax_id, s.customer_name FROM wa_warranty w "
                + "JOIN kiosk_sale s ON s.id = w.kiosk_sale_id WHERE w.contact_id = ? AND w.status <> 'ANULADA' "
                + "AND s.customer_tax_id IS NOT NULL AND UPPER(s.customer_tax_id) NOT IN ('', 'CF', 'C/F') "
                + "ORDER BY w.id DESC LIMIT 1", contactId);
        if (!invoices.isEmpty()) {
            out.put("taxId", invoices.get(0).get("customer_tax_id"));
            out.put("taxName", invoices.get(0).get("customer_name"));
        }
        List<String> benefits = new ArrayList<>();
        for (Map<String, Object> d : scheduledFor(contactId)) {
            int maxUses = ((Number) d.get("max_uses_per_customer")).intValue();
            if (maxUses == 0 || ((Number) d.get("used")).intValue() < maxUses) {
                benefits.add(d.get("name") + ": " + benefitOf(d) + " (hasta el " + d.get("ends_on") + ")");
            }
        }
        out.put("discounts", benefits);
        return out;
    }

    private Quote normalQuote(Map<String, Object> w, String realCode, Long warrantyId, Long contactId, String customer,
                              BigDecimal eligibleBase, BigDecimal purchaseBase) {
        int validDays = settings.getInt(WaSettingsService.CODE_VALID_DAYS, 90);
        LocalDate issued = w.get("starts_on") instanceof java.sql.Date d ? d.toLocalDate()
                : ((Timestamp) w.get("created_at")).toLocalDateTime().toLocalDate();
        if (validDays > 0 && LocalDate.now().isAfter(issued.plusDays(validDays))) {
            return Quote.rejected(realCode, "El código venció el " + issued.plusDays(validDays) + ".");
        }
        int maxUses = settings.getInt(WaSettingsService.CODE_MAX_USES, 1);
        int used = usesOf(warrantyId);
        if (maxUses > 0 && used >= maxUses) {
            return Quote.rejected(realCode, maxUses == 1 ? "El cliente ya usó el descuento de su última compra." : "El código ya se usó " + used + " veces.");
        }
        BigDecimal min = decimal(WaSettingsService.CODE_MIN_PURCHASE);
        BigDecimal purchase = purchaseBase == null ? BigDecimal.ZERO : purchaseBase;
        if (min.signum() > 0 && purchase.compareTo(min) < 0) {
            return Quote.rejected(realCode, "El código pide una compra mínima de Q " + min.setScale(2, RoundingMode.HALF_UP) + ".");
        }
        BigDecimal base = eligibleBase == null ? BigDecimal.ZERO : eligibleBase.max(BigDecimal.ZERO);
        BigDecimal discount = discountFor(base);
        if (discount.signum() <= 0) {
            return Quote.rejected(realCode, "Ningún producto de esta compra acepta descuento.");
        }
        return new Quote(true, false, realCode, discount, "Código " + realCode + ": " + benefitText() + ".",
                warrantyId, contactId, customer);
    }

    // ------------------------------------------------------------------ cumpleaños

    public static final String REASON_BIRTHDAY = "CUMPLE";

    public boolean birthdayEnabled() {
        return settings.getBool(WaSettingsService.BIRTHDAY_ENABLED) && settings.tablesReady()
                && decimal(WaSettingsService.BIRTHDAY_DISCOUNT_VALUE).signum() > 0;
    }

    public String birthdayBenefitText() {
        return decimal(WaSettingsService.BIRTHDAY_DISCOUNT_VALUE).min(HUNDRED).stripTrailingZeros().toPlainString()
                + " % de descuento";
    }

    /**
     * Días en que vale el descuento alrededor del cumpleaños que cae más cerca de {@code today}, o null si hoy no
     * entra. El 29 de febrero se celebra el 28 en años no bisiestos.
     */
    public LocalDate[] birthdayWindow(int day, int month, LocalDate today) {
        int before = Math.max(0, settings.getInt(WaSettingsService.BIRTHDAY_DAYS_BEFORE, 0));
        int after = Math.max(0, settings.getInt(WaSettingsService.BIRTHDAY_DAYS_AFTER, 7));
        for (int year = today.getYear() - 1; year <= today.getYear() + 1; year++) {
            LocalDate date = java.time.YearMonth.of(year, month).atDay(Math.min(day, java.time.YearMonth.of(year, month).lengthOfMonth()));
            LocalDate from = date.minusDays(before);
            LocalDate to = date.plusDays(after);
            if (!today.isBefore(from) && !today.isAfter(to)) {
                return new LocalDate[]{from, to};
            }
        }
        return null;
    }

    /** Descuento de cumpleaños para esta compra, o null si no toca (apagado, sin cumpleaños, fuera de fecha o ya usado). */
    private Quote birthdayQuote(String code, Long warrantyId, Long contactId, String customer, BigDecimal base) {
        if (!birthdayEnabled() || contactId == null || base.signum() <= 0) {
            return null;
        }
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList("SELECT birth_day, birth_month FROM wa_contact WHERE id = ? AND birth_month IS NOT NULL",
                    contactId);
        } catch (Exception ex) {
            return null;
        }
        if (rows.isEmpty()) {
            return null;
        }
        LocalDate today = com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime.today();
        LocalDate[] window = birthdayWindow(((Number) rows.get(0).get("birth_day")).intValue(),
                ((Number) rows.get(0).get("birth_month")).intValue(), today);
        if (window == null) {
            return null;
        }
        // Una vez por cumpleaños: no debe haber otro uso desde que abrió esta ventana.
        Integer used = jdbc.queryForObject("SELECT COUNT(*) FROM wa_code_redemption WHERE contact_id = ? AND reason = ? "
                        + "AND reverted_at IS NULL AND created_at >= ?", Integer.class, contactId, REASON_BIRTHDAY,
                Timestamp.valueOf(window[0].minusDays(1).atStartOfDay()));
        if (used != null && used > 0) {
            return null;
        }
        BigDecimal discount = base.multiply(decimal(WaSettingsService.BIRTHDAY_DISCOUNT_VALUE).min(HUNDRED))
                .divide(HUNDRED, 2, RoundingMode.HALF_UP).min(base);
        if (discount.signum() <= 0) {
            return null;
        }
        return new Quote(true, false, code, discount, "🎂 Cumpleaños: " + birthdayBenefitText() + " con el código " + code + ".",
                warrantyId, contactId, customer, REASON_BIRTHDAY);
    }

    /** Por qué hoy no hay descuento de cumpleaños (cuando el descuento normal del código está apagado). */
    private String birthdayRejection(Long contactId) {
        List<Map<String, Object>> rows = List.of();
        try {
            if (contactId != null) {
                rows = jdbc.queryForList("SELECT birth_day, birth_month FROM wa_contact WHERE id = ? AND birth_month IS NOT NULL",
                        contactId);
            }
        } catch (Exception ex) {
            // sin las columnas todavía: se trata como cliente sin cumpleaños
        }
        if (rows.isEmpty()) {
            return "Este cliente no tiene cumpleaños registrado: el código solo da descuento en los días de su cumpleaños.";
        }
        int day = ((Number) rows.get(0).get("birth_day")).intValue();
        int month = ((Number) rows.get(0).get("birth_month")).intValue();
        LocalDate today = com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime.today();
        if (birthdayWindow(day, month, today) != null) {
            return "Este cliente ya usó su descuento de cumpleaños.";
        }
        return "El descuento de cumpleaños de este cliente vale alrededor del " + day + "/" + month
                + ". Hoy el código no da descuento.";
    }

    BigDecimal discountFor(BigDecimal base) {
        BigDecimal value = decimal(WaSettingsService.CODE_DISCOUNT_VALUE);
        if (value.signum() <= 0 || base.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal discount = "AMOUNT".equalsIgnoreCase(settings.get(WaSettingsService.CODE_DISCOUNT_TYPE).trim())
                ? value
                : base.multiply(value.min(HUNDRED)).divide(HUNDRED, 2, RoundingMode.HALF_UP);
        return discount.min(base).setScale(2, RoundingMode.HALF_UP);
    }

    /** Registra el uso dentro de la transacción de la venta (si la venta falla, el uso tampoco queda). */
    public void redeem(Quote quote, String channel, long saleId, String saleNumber, BigDecimal saleTotal,
                       BigDecimal discount, Long userId) {
        if (quote == null || !quote.applies() || quote.warrantyId() == null) {
            return;
        }
        Object[] base = {quote.warrantyId(), quote.code(), quote.contactId(), channel, saleId, saleNumber, saleTotal,
                discount.setScale(2, RoundingMode.HALF_UP), userId, Timestamp.valueOf(LocalDateTime.now())};
        if (quote.reason() == null) {
            // Sin la columna reason (SQL sin correr) el código normal se sigue cobrando igual.
            jdbc.update("INSERT INTO wa_code_redemption (warranty_id, code, contact_id, channel, sale_id, sale_number, sale_total, "
                    + "discount_amount, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", base);
            return;
        }
        if (quote.discountId() != null) {
            Object[] withDiscount = java.util.Arrays.copyOf(base, base.length + 2);
            withDiscount[base.length] = quote.reason();
            withDiscount[base.length + 1] = quote.discountId();
            jdbc.update("INSERT INTO wa_code_redemption (warranty_id, code, contact_id, channel, sale_id, sale_number, sale_total, "
                    + "discount_amount, created_by, created_at, reason, discount_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    withDiscount);
            return;
        }
        Object[] withReason = java.util.Arrays.copyOf(base, base.length + 1);
        withReason[base.length] = quote.reason();
        jdbc.update("INSERT INTO wa_code_redemption (warranty_id, code, contact_id, channel, sale_id, sale_number, sale_total, "
                + "discount_amount, created_by, created_at, reason) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", withReason);
    }

    /** Anulación de la venta donde se usó el código: el uso se revierte y el código vuelve a servir. */
    public void revertSale(String channel, long saleId, String reason) {
        if (!settings.tablesReady()) {
            return;
        }
        try {
            jdbc.update("UPDATE wa_code_redemption SET reverted_at = ?, revert_reason = ? WHERE channel = ? AND sale_id = ? "
                    + "AND reverted_at IS NULL", Timestamp.valueOf(LocalDateTime.now()), reason, channel, saleId);
        } catch (Exception ex) {
            log.warn("Código de cliente: no se pudo revertir el uso de la venta {}: {}", saleId, ex.getMessage());
        }
    }

    /** Código de la garantía de una venta de kiosco (para mencionarlo en los mensajes). */
    public String codeOfKioskSale(long saleId) {
        List<String> rows = jdbc.queryForList("SELECT code FROM wa_warranty WHERE kiosk_sale_id = ?", String.class, saleId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** Códigos vigentes de un contacto (para el bot). */
    public List<Map<String, Object>> activeCodesOf(long contactId) {
        return jdbc.queryForList("SELECT w.code, w.starts_on, w.ends_on, w.sale_number, "
                + "(SELECT COUNT(*) FROM wa_code_redemption r WHERE r.warranty_id = w.id AND r.reverted_at IS NULL "
                + "AND COALESCE(r.reason, '') <> '" + REASON_TRACKED + "') AS uses "
                + "FROM wa_warranty w WHERE w.contact_id = ? AND w.status = 'ACTIVA' AND w.code IS NOT NULL "
                + "ORDER BY w.id DESC LIMIT 3", contactId);
    }

    // ------------------------------------------------------------------ búsqueda (garantía)

    /**
     * Busca garantías por código, celular o número de venta / factura. Devuelve la venta, sus productos, el estado de la
     * garantía y si el código todavía sirve como descuento.
     */
    public List<Map<String, Object>> search(String rawQuery) {
        String q = rawQuery == null ? "" : rawQuery.trim();
        if (q.length() < 3 || !settings.tablesReady()) {
            return List.of();
        }
        String norm = normalize(q);
        String phone8 = last8(q);
        List<Object> args = new ArrayList<>(List.of(norm, "%" + norm, q, q));
        String byPhone = "";
        if (phone8 != null) {
            byPhone = "OR RIGHT(w.phone, 8) = ? ";
            args.add(phone8);
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT w.*, s.sale_date, s.total_amount AS sale_total, "
                        + "l.name AS kiosk_name FROM wa_warranty w LEFT JOIN kiosk_sale s ON s.id = w.kiosk_sale_id "
                        + "LEFT JOIN locations l ON l.id = s.kiosk_location_id "
                        + "WHERE REPLACE(UPPER(w.code), '-', '') = ? OR REPLACE(UPPER(w.code), '-', '') LIKE ? "
                        + "OR UPPER(w.sale_number) = UPPER(?) OR UPPER(COALESCE(w.invoice_label, '')) = UPPER(?) "
                        + byPhone + "ORDER BY w.id DESC LIMIT 30", args.toArray());
        int validDays = settings.getInt(WaSettingsService.CODE_VALID_DAYS, 90);
        int maxUses = settings.getInt(WaSettingsService.CODE_MAX_USES, 1);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> w : rows) {
            Map<String, Object> r = new LinkedHashMap<>(w);
            r.remove("token");
            long id = ((Number) w.get("id")).longValue();
            r.put("items", jdbc.queryForList("SELECT product_name, color_name, quantity FROM kiosk_sale_item "
                    + "WHERE kiosk_sale_id = ? ORDER BY id", w.get("kiosk_sale_id")));
            r.put("redemptions", jdbc.queryForList("SELECT sale_number, discount_amount, created_at, reverted_at "
                    + "FROM wa_code_redemption WHERE warranty_id = ? ORDER BY id DESC", id));
            String status = String.valueOf(w.get("status"));
            LocalDate ends = w.get("ends_on") instanceof java.sql.Date d ? d.toLocalDate() : null;
            r.put("warrantyState", "ANULADA".equals(status) ? "ANULADA"
                    : "PENDIENTE_FACTURA".equals(status) ? "PENDIENTE"
                    : ends != null && LocalDate.now().isAfter(ends) ? "VENCIDA" : "ACTIVA");
            LocalDate issued = w.get("starts_on") instanceof java.sql.Date d ? d.toLocalDate() : null;
            int used = usesOf(id);
            String codeState;
            if (!"ACTIVA".equals(status)) {
                codeState = "NO_DISPONIBLE";
            } else if (maxUses > 0 && used >= maxUses) {
                codeState = "USADO";
            } else if (validDays > 0 && issued != null && LocalDate.now().isAfter(issued.plusDays(validDays))) {
                codeState = "VENCIDO";
            } else {
                codeState = "DISPONIBLE";
            }
            r.put("codeState", codeState);
            r.put("claimsReady", claims.ready());
            r.put("claims", claims.forWarranty(id));
            r.put("codeExpires", validDays > 0 && issued != null ? issued.plusDays(validDays).toString() : null);
            out.add(r);
        }
        return out;
    }

    // ------------------------------------------------------------------ utilidades

    /**
     * Garantía con la que se cobra el código: la venta activa más reciente del cliente dueño del código. Acepta el
     * código del cliente y también los códigos de sus ventas viejas (cuando cada venta traía uno distinto).
     * Trae «owner_phone» = celular del cliente.
     */
    private Map<String, Object> findByCode(String code, boolean lock) {
        String norm = normalize(code);
        if (norm.length() < 4) {
            return null;
        }
        if (!uniqueReady()) {
            return findWarrantyByCode(norm, lock);
        }
        String prefix = normalize(settings.get(WaSettingsService.CODE_PREFIX));
        for (String candidate : new String[]{norm, prefix + norm}) { // «7K3P» = solo dictaron la parte final
            List<Map<String, Object>> contacts = jdbc.queryForList("SELECT id, phone, customer_code FROM wa_contact "
                    + "WHERE REPLACE(UPPER(customer_code), '-', '') = ? " + (lock ? "FOR UPDATE" : ""), candidate);
            if (contacts.isEmpty()) {
                contacts = jdbc.queryForList("SELECT c.id, c.phone, c.customer_code FROM wa_warranty w "
                        + "JOIN wa_contact c ON c.id = w.contact_id WHERE REPLACE(UPPER(w.code), '-', '') = ? LIMIT 1", candidate);
                if (!contacts.isEmpty() && lock) {
                    jdbc.queryForList("SELECT id FROM wa_contact WHERE id = ? FOR UPDATE", contacts.get(0).get("id"));
                }
            }
            if (contacts.isEmpty()) {
                continue;
            }
            Map<String, Object> contact = contacts.get(0);
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM wa_warranty WHERE contact_id = ? "
                    + "ORDER BY (status = 'ACTIVA') DESC, id DESC LIMIT 1", contact.get("id"));
            if (rows.isEmpty()) {
                return null;
            }
            Map<String, Object> w = new LinkedHashMap<>(rows.get(0));
            w.put("owner_phone", contact.get("phone"));
            if (contact.get("customer_code") != null) {
                w.put("code", contact.get("customer_code"));
            }
            return w;
        }
        return findWarrantyByCode(norm, lock);
    }

    private Map<String, Object> findWarrantyByCode(String norm, boolean lock) {
        String sql = "SELECT * FROM wa_warranty WHERE REPLACE(UPPER(code), '-', '') = ? "
                + "ORDER BY (status = 'ACTIVA') DESC, id DESC LIMIT 1 " + (lock ? "FOR UPDATE" : "");
        List<Map<String, Object>> rows = jdbc.queryForList(sql, norm);
        if (rows.isEmpty()) {
            // Solo dictaron la parte final («7K3P»): se busca con el prefijo actual.
            rows = jdbc.queryForList(sql, normalize(settings.get(WaSettingsService.CODE_PREFIX)) + norm);
        }
        return rows.isEmpty() ? null : rows.get(0);
    }

    private int usesOf(long warrantyId) {
        // Solo los usos de la regla general: cumpleaños y descuentos programados llevan su propia cuenta.
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM wa_code_redemption WHERE warranty_id = ? AND reverted_at IS NULL "
                + "AND reason IS NULL", Integer.class, warrantyId);
        return n == null ? 0 : n;
    }

    private BigDecimal decimal(String key) {
        try {
            String raw = settings.get(key).trim().replace(",", ".");
            return raw.isEmpty() ? BigDecimal.ZERO : new BigDecimal(raw).max(BigDecimal.ZERO);
        } catch (NumberFormatException ex) {
            return BigDecimal.ZERO;
        }
    }
}
