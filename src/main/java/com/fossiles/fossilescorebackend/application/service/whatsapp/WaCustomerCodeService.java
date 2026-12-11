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
 * Código de cliente = código de la garantía (FOS-7K3P). Uno por venta de kiosco con celular.
 * <ul>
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

    /**
     * Resultado de revisar un código para una compra.
     * applies = se aplica el descuento; blocking = el código no sirve (la venta no debe seguir con él).
     */
    public record Quote(boolean applies, boolean blocking, String code, BigDecimal discount, String message,
                        Long warrantyId, Long contactId, String customerName, String reason) {
        public Quote(boolean applies, boolean blocking, String code, BigDecimal discount, String message,
                     Long warrantyId, Long contactId, String customerName) {
            this(applies, blocking, code, discount, message, warrantyId, contactId, customerName, null);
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
            if (n == null || n == 0) {
                return candidate;
            }
        }
        return prefix + "-" + random(8);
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
        r.put("enabled", settings.getBool(WaSettingsService.CODE_DISCOUNT_ENABLED));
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
        if (!codeOn && !birthdayEnabled()) {
            return Quote.rejected(code, "El descuento con código de cliente está apagado (Marketing > WhatsApp > Kioscos).");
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
        String owner = last8((String) w.get("phone"));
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
        BigDecimal eligible = eligibleBase == null ? BigDecimal.ZERO : eligibleBase.max(BigDecimal.ZERO);
        // Cumpleaños: vale con cualquier código del cliente aunque ya esté usado o vencido, una vez al año.
        Quote birthday = birthdayQuote(realCode, warrantyId, contactId, customer, eligible);
        Quote normal = codeOn
                ? normalQuote(w, realCode, warrantyId, contactId, customer, eligible, purchaseBase)
                : Quote.rejected(realCode, birthdayRejection(contactId));
        if (birthday != null && (!normal.applies() || birthday.discount().compareTo(normal.discount()) >= 0)) {
            return birthday;
        }
        return normal;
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
            return Quote.rejected(realCode, maxUses == 1 ? "El código ya se usó." : "El código ya se usó " + used + " veces.");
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
                + "(SELECT COUNT(*) FROM wa_code_redemption r WHERE r.warranty_id = w.id AND r.reverted_at IS NULL) AS uses "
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
            r.put("codeExpires", validDays > 0 && issued != null ? issued.plusDays(validDays).toString() : null);
            out.add(r);
        }
        return out;
    }

    // ------------------------------------------------------------------ utilidades

    private Map<String, Object> findByCode(String code, boolean lock) {
        String norm = normalize(code);
        if (norm.length() < 4) {
            return null;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM wa_warranty WHERE REPLACE(UPPER(code), '-', '') = ? "
                + (lock ? "FOR UPDATE" : ""), norm);
        if (rows.isEmpty()) {
            // Solo dictaron la parte final («7K3P»): se busca con el prefijo actual.
            String prefix = normalize(settings.get(WaSettingsService.CODE_PREFIX));
            rows = jdbc.queryForList("SELECT * FROM wa_warranty WHERE REPLACE(UPPER(code), '-', '') = ? "
                    + (lock ? "FOR UPDATE" : ""), prefix + norm);
        }
        return rows.isEmpty() ? null : rows.get(0);
    }

    private int usesOf(long warrantyId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM wa_code_redemption WHERE warranty_id = ? AND reverted_at IS NULL",
                Integer.class, warrantyId);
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
