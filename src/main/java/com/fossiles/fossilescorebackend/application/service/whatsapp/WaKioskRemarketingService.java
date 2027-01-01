package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Kioscos → WhatsApp.
 * <ol>
 *   <li>Al registrar la venta (POS) con teléfono y permiso: crea/actualiza el contacto con etiquetas KIOSCO y
 *   KIOSCO_&lt;código&gt;, y deja la garantía en PENDIENTE_FACTURA.</li>
 *   <li>Cuando la factura FEL queda CERTIFIED: activa la garantía (N meses), encola la plantilla de factura con el
 *   enlace público y programa la oferta de venta cruzada (reglas de «combina con») para dentro de N días.</li>
 *   <li>Si la venta se anula: cancela lo pendiente y anula la garantía.</li>
 * </ol>
 * Todo corre DESPUÉS del commit de la venta/factura y en su propia transacción: un error aquí nunca deshace una venta
 * ni una certificación FEL.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaKioskRemarketingService {

    static final String SOURCE = "KIOSK_SALE";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final WaSettingsService settings;
    private final WaStore store;
    private final ObjectMapper objectMapper;
    private final PlatformTransactionManager transactionManager;
    private final WaCustomerCodeService codes;
    private final WaBotRuleService botRules;

    // ------------------------------------------------------------------ ganchos (llamados desde POS / FEL)

    /**
     * POS: la venta se guardó (o se le agregó el celular después). Automático: toda venta con un celular válido recibe
     * su factura + garantía por WhatsApp. Las ofertas son aparte: solo con permiso ({@code offersAccepted}, la casilla
     * del cobro).
     */
    public void onSaleCreated(Long saleId, String phone, String name, boolean offersAccepted) {
        onSaleCreated(saleId, phone, name, offersAccepted, null, null, null, null);
    }

    /** Igual, con el sexo (HOMBRE / MUJER) y la fecha de nacimiento (día, mes y año) que la encargada anotó en el cobro. */
    public void onSaleCreated(Long saleId, String phone, String name, boolean offersAccepted, String gender,
                              Integer birthDay, Integer birthMonth, Integer birthYear) {
        if (saleId == null || WaPhone.normalize(phone) == null) {
            return;
        }
        afterCommit("venta " + saleId, () -> registerSale(saleId, phone, name, offersAccepted));
        // Aparte de la venta: si faltan las columnas (SQL sin correr), la factura y la garantía salen igual.
        if (WaStore.normalizeGender(gender) != null || WaStore.validBirthday(birthDay, birthMonth)
                || WaStore.validBirthYear(birthYear)) {
            afterCommit("perfil venta " + saleId, () -> {
                List<Long> ids = jdbc.queryForList("SELECT id FROM wa_contact WHERE phone = ?", Long.class,
                        WaPhone.normalize(phone));
                if (!ids.isEmpty() && kioskAllowed(saleHeader(saleId))) {
                    store.setProfile(ids.get(0), gender, birthDay, birthMonth, false);
                    store.setBirthYear(ids.get(0), birthYear, false);
                }
            });
        }
    }

    /** FEL: la factura de una venta de kiosco quedó certificada. */
    public void onInvoiceCertified(Long saleId) {
        if (saleId == null) {
            return;
        }
        afterCommit("factura venta " + saleId, () -> activate(saleId));
    }

    /** POS/FEL: la venta o su factura se anuló. */
    public void onSaleVoided(Long saleId) {
        if (saleId == null) {
            return;
        }
        afterCommit("anulación venta " + saleId, () -> {
            store.cancelForSource(SOURCE, saleId, "Venta anulada");
            jdbc.update("UPDATE wa_warranty SET status = 'ANULADA' WHERE kiosk_sale_id = ?", saleId);
            // Si en esta venta se usó un código de cliente, el uso se revierte y el código vuelve a servir.
            codes.revertSale(WaCustomerCodeService.CH_KIOSCO, saleId, "Venta anulada");
        });
    }

    private void afterCommit(String label, Runnable work) {
        Runnable safe = () -> {
            if (!settings.tablesReady()) {
                return;
            }
            try {
                TransactionTemplate tx = new TransactionTemplate(transactionManager);
                tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
                tx.executeWithoutResult(status -> work.run());
            } catch (Exception ex) {
                log.warn("WhatsApp kioscos: no se pudo procesar {}: {}", label, ex.getMessage());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    safe.run();
                }
            });
        } else {
            safe.run();
        }
    }

    // ------------------------------------------------------------------ lógica

    void registerSale(Long saleId, String rawPhone, String name, boolean offersAccepted) {
        String phone = WaPhone.normalize(rawPhone);
        Map<String, Object> sale = saleHeader(saleId);
        if (sale == null || phone == null) {
            return;
        }
        // Piloto: fuera de los kioscos habilitados no se crea contacto, garantía ni mensajes.
        if (!kioskAllowed(sale)) {
            return;
        }
        // Las ventas del kiosco de prueba también mandan factura (la del ambiente de pruebas FEL) + garantía; el modo
        // de envío PRUEBA limita a qué números sale. El contacto queda con la etiqueta PRUEBA para distinguirlo.
        List<String> tags = new ArrayList<>();
        tags.add(WaStore.CH_KIOSCO);
        if (Boolean.TRUE.equals(sale.get("test_sale"))) {
            tags.add("PRUEBA");
        }
        Object kioskCode = sale.get("kiosk_code");
        if (kioskCode != null) {
            tags.add("KIOSCO_" + kioskCode);
        }
        for (Map<String, Object> item : saleItems(saleId)) {
            Object cat = item.get("category_code");
            if (cat != null) {
                tags.add("COMPRO_" + cat);
            }
        }
        String contactName = cleanName(name, (String) sale.get("customer_name"));
        // Dar el celular solo sirve para la factura y la garantía; el permiso de ofertas es la casilla del cobro.
        long contactId = store.upsertContact(phone, contactName, tags, offersAccepted ? Boolean.TRUE : null,
                offersAccepted ? "POS: aceptó ofertas en la venta " + sale.get("sale_number") : null);
        Integer exists = jdbc.queryForObject("SELECT COUNT(*) FROM wa_warranty WHERE kiosk_sale_id = ?", Integer.class, saleId);
        if (exists == null || exists == 0) {
            jdbc.update("INSERT INTO wa_warranty (kiosk_sale_id, contact_id, token, code, customer_name, phone, sale_number, "
                            + "status, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDIENTE_FACTURA', ?)",
                    saleId, contactId, newToken(), codes.codeForContact(contactId), contactName, phone, sale.get("sale_number"),
                    LocalDateTime.now());
        }
        // Si la factura ya estaba certificada (p. ej. se reenvió el contacto después), activar de una vez.
        if ("CERTIFIED".equals(sale.get("fel_status"))) {
            activate(saleId);
        }
    }

    void activate(Long saleId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM wa_warranty WHERE kiosk_sale_id = ?", saleId);
        if (rows.isEmpty()) {
            // Venta sin registro previo (p. ej. certificada desde Reportes): si tiene celular, registrarla ahora.
            Map<String, Object> sale = saleHeader(saleId);
            if (sale != null && WaPhone.normalize((String) sale.get("phone")) != null) {
                registerSale(saleId, (String) sale.get("phone"), null, false); // registra y activa (ya certificada)
            }
            return;
        }
        Map<String, Object> warranty = rows.get(0);
        if (!"PENDIENTE_FACTURA".equals(warranty.get("status"))) {
            return; // ya activada: la recertificación no duplica mensajes
        }
        Map<String, Object> sale = saleHeader(saleId);
        if (sale == null) {
            return;
        }
        LocalDate start = sale.get("sale_date") instanceof java.sql.Date d ? d.toLocalDate() : LocalDate.now();
        int months = Math.max(0, settings.getInt(WaSettingsService.WARRANTY_MONTHS, 3));
        LocalDate end = start.plusMonths(months);
        String invoiceLabel = invoiceLabel(sale);
        jdbc.update("UPDATE wa_warranty SET status = 'ACTIVA', starts_on = ?, ends_on = ?, invoice_label = ?, "
                        + "fel_uuid = ?, total_amount = ? WHERE id = ?",
                start, end, invoiceLabel, sale.get("fel_uuid"), sale.get("total_amount"), warranty.get("id"));

        long contactId = ((Number) warranty.get("contact_id")).longValue();
        String phone = (String) warranty.get("phone");
        String name = greetingName((String) warranty.get("customer_name"));

        // Con el envío apagado no se encola nada: la garantía queda registrada y al encender no sale una avalancha.
        boolean sending = !"OFF".equals(settings.sendMode());
        if (sending && settings.getBool(WaSettingsService.INVOICE_ENABLED)
                && !store.existsForSource(SOURCE, saleId, WaStore.P_INVOICE)) {
            enqueueInvoice(saleId, warranty, invoiceLabel, (BigDecimal) sale.get("total_amount"), end, months);
        }
        if (sending && settings.getBool(WaSettingsService.CROSS_SELL_ENABLED)
                && !store.existsForSource(SOURCE, saleId, WaStore.P_CROSS_SELL)) {
            scheduleCrossSell(saleId, contactId, phone, name);
        }
    }

    /**
     * Marketing: manda (o vuelve a mandar) la factura + garantía de una venta ya certificada. Sirve para las ventas que
     * se certificaron con el envío apagado. Respeta el modo de envío: en PRUEBA solo sale a los números de prueba.
     */
    public String resendInvoice(long warrantyId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM wa_warranty WHERE id = ?", warrantyId);
        if (rows.isEmpty()) {
            return "No se encontró la garantía.";
        }
        Map<String, Object> warranty = rows.get(0);
        if (!"ACTIVA".equals(warranty.get("status"))) {
            return "Solo se puede enviar una garantía activa (con la factura certificada).";
        }
        if ("OFF".equals(settings.sendMode())) {
            return "El envío está apagado. Ponlo en Prueba o En vivo en Configuración.";
        }
        if (WaPhone.normalize((String) warranty.get("phone")) == null) {
            return "La garantía no tiene un celular válido.";
        }
        long saleId = ((Number) warranty.get("kiosk_sale_id")).longValue();
        LocalDate end = warranty.get("ends_on") instanceof java.sql.Date d ? d.toLocalDate() : LocalDate.now();
        enqueueInvoice(saleId, warranty, (String) warranty.get("invoice_label"), (BigDecimal) warranty.get("total_amount"),
                end, Math.max(0, settings.getInt(WaSettingsService.WARRANTY_MONTHS, 3)));
        return null;
    }

    private void enqueueInvoice(Long saleId, Map<String, Object> warranty, String invoiceLabel, BigDecimal total,
                                LocalDate end, int months) {
        long contactId = ((Number) warranty.get("contact_id")).longValue();
        String phone = (String) warranty.get("phone");
        String name = greetingName((String) warranty.get("customer_name"));
        String code = warranty.get("code") == null ? "" : warranty.get("code").toString();
        List<String> params = List.of(
                name,
                invoiceLabel == null ? "" : invoiceLabel,
                money(total),
                end.format(DATE),
                // {{5}}: código de cliente (reclama la garantía con él y, si está activo, es su descuento).
                code.isEmpty() ? "-" : code,
                // El enlace va en el botón «Ver Factura» de la plantilla, no en el texto.
                WhatsAppCloudClient.BUTTON_PREFIX + warrantyUrl((String) warranty.get("token")));
        store.enqueue(WaStore.Draft.builder()
                .contactId(contactId).phone(phone).channel(WaStore.CH_KIOSCO).purpose(WaStore.P_INVOICE)
                .msgType("TEMPLATE")
                .templateName(settings.get(WaSettingsService.INVOICE_TEMPLATE))
                .templateLang(settings.get(WaSettingsService.INVOICE_TEMPLATE_LANG))
                .templateParams(json(params))
                .body(previewInvoice(params, months))
                .sourceType(SOURCE).sourceId(saleId)
                .build());
    }

    /** Busca la primera regla activa que aplique a algo de lo comprado y que no ofrezca algo que ya compró. */
    private void scheduleCrossSell(Long saleId, long contactId, String phone, String name) {
        List<Map<String, Object>> items = saleItems(saleId);
        if (items.isEmpty()) {
            return;
        }
        Set<Long> boughtProducts = new HashSet<>();
        for (Map<String, Object> item : items) {
            boughtProducts.add(((Number) item.get("product_id")).longValue());
        }
        List<Map<String, Object>> rules = jdbc.queryForList(
                "SELECT r.*, p.name AS target_name, p.sale_price AS target_price, p.audience_category AS target_audience, "
                        + "COALESCE(p.cincho_for_kids, false) AS target_kids, tc.name AS target_category_name "
                        + "FROM wa_cross_sell_rule r LEFT JOIN product p ON p.id = r.target_product_id "
                        + "LEFT JOIN product_category tc ON tc.id = r.target_category_id "
                        + "WHERE r.active = TRUE ORDER BY r.priority, r.id");
        for (Map<String, Object> rule : rules) {
            Long target = rule.get("target_product_id") instanceof Number n ? n.longValue() : null;
            Long targetCategory = rule.get("target_category_id") instanceof Number n ? n.longValue() : null;
            if ((target == null && targetCategory == null) || (target != null && boughtProducts.contains(target))) {
                continue;
            }
            String targetAudience = WaAudience.of((String) rule.get("target_audience"), Boolean.TRUE.equals(rule.get("target_kids")));
            Map<String, Object> matched = null;
            String categoryOffer = null;
            for (Map<String, Object> item : items) {
                if (!ruleMatches(rule, item)) {
                    continue;
                }
                if (target != null) {
                    if (audienceOk(rule, item, targetAudience)) {
                        matched = item;
                        break;
                    }
                    continue;
                }
                // Regla que ofrece una categoría: se ofrece la categoría en general («Cinchos para dama»), nunca un estilo
                // en particular, para no sesgar al cliente. Solo se revisa que haya algo de esa categoría para su público.
                Map<String, Object> pick = pickFromCategory(targetCategory, rule, item, boughtProducts);
                if (pick != null) {
                    categoryOffer = categoryOffer((String) rule.get("target_category_name"), (String) pick.get("offer_audience"));
                    matched = item;
                    break;
                }
            }
            if (matched == null) {
                continue;
            }
            LocalDateTime when = offerTime(rule);
            String offer = rule.get("offer_text") != null && !rule.get("offer_text").toString().isBlank()
                    ? rule.get("offer_text").toString()
                    : categoryOffer != null ? "Tenemos varios estilos para elegir"
                    : money((BigDecimal) rule.get("target_price"));
            // El descuento solo existe con el código único del cliente: la encargada lo cobra ingresándolo en el kiosco.
            String code = codes.codeOfKioskSale(saleId);
            if (code != null && codes.enabled()) {
                offer = offer + " · presenta tu código " + code + " en el kiosco y la encargada te aplica "
                        + codes.benefitText();
            }
            List<String> params = List.of(
                    name,
                    niceProduct((String) matched.get("product_name")),
                    categoryOffer != null ? categoryOffer : niceProduct((String) rule.get("target_name")),
                    offer);
            store.enqueue(WaStore.Draft.builder()
                    .contactId(contactId).phone(phone).channel(WaStore.CH_KIOSCO).purpose(WaStore.P_CROSS_SELL)
                    .msgType("TEMPLATE")
                    .templateName(rule.get("template_name") != null && !rule.get("template_name").toString().isBlank()
                            ? rule.get("template_name").toString()
                            : settings.get(WaSettingsService.CROSS_SELL_TEMPLATE))
                    .templateLang(settings.get(WaSettingsService.CROSS_SELL_TEMPLATE_LANG))
                    .templateParams(json(params))
                    .body("¡Hola " + params.get(0) + "! 👋\n"
                            + "Esperamos que estés disfrutando tu " + params.get(1) + " 😊\n\n"
                            + "Encontramos algo que combina perfecto con lo que te llevaste 👇\n"
                            + "🛍️ *" + params.get(2) + "*\n"
                            + "🎁 *Solo para ti:* " + params.get(3) + "\n\n"
                            + "¿Te lo apartamos? Responde *SÍ* y te ayudamos, o pasa por cualquier kiosco Fossiles 💛")
                    .sourceType(SOURCE).sourceId(saleId)
                    .scheduledAt(when)
                    .build());
            return; // una sola oferta por venta
        }
    }

    /**
     * Cuándo sale la oferta, en hora del servidor (es la que compara la cola). La espera de la regla va en
     * {@code delay_days} medida en {@code delay_unit}:
     * <ul>
     *   <li>DIAS: ese día a la hora de envío, en hora de Guatemala.</li>
     *   <li>SEGUNDOS, MINUTOS u HORAS: desde que se certifica la factura. En modo LIVE no se escribe de noche: lo que
     *   caiga fuera de 8:00–21:00 de Guatemala pasa a la siguiente hora de envío.</li>
     *   <li>DIA_15, DIA_30 o QUINCENA (15 o 30, el que llegue primero): el próximo de esos días del mes a la hora de
     *   envío; {@code delay_days} son los días mínimos que deben pasar desde la compra (1 si no se indica).</li>
     * </ul>
     */
    private LocalDateTime offerTime(Map<String, Object> rule) {
        int[] monthDays = monthDaysOf(String.valueOf(rule.get("delay_unit")));
        if (monthDays != null) {
            int minDays = rule.get("delay_days") instanceof Number n ? Math.max(0, n.intValue()) : 1;
            int sendHour = Math.min(20, Math.max(8, settings.getInt(WaSettingsService.CROSS_SELL_SEND_HOUR, 11)));
            return toServerTime(nextMonthDay(GuatemalaDateTime.today().plusDays(minDays), monthDays).atTime(sendHour, 0));
        }
        int amount = Math.max(0, rule.get("delay_days") instanceof Number n
                ? n.intValue()
                : settings.getInt(WaSettingsService.CROSS_SELL_DELAY_DAYS, 7));
        int hour = Math.min(20, Math.max(8, settings.getInt(WaSettingsService.CROSS_SELL_SEND_HOUR, 11)));
        ChronoUnit unit = switch (String.valueOf(rule.get("delay_unit"))) {
            case "SEGUNDOS" -> ChronoUnit.SECONDS;
            case "MINUTOS" -> ChronoUnit.MINUTES;
            case "HORAS" -> ChronoUnit.HOURS;
            default -> ChronoUnit.DAYS;
        };
        if (unit == ChronoUnit.DAYS) {
            return toServerTime(GuatemalaDateTime.today().plusDays(amount).atTime(hour, 0));
        }
        LocalDateTime local = GuatemalaDateTime.now().plus(amount, unit);
        if ("LIVE".equals(settings.sendMode()) && (local.getHour() < 8 || local.getHour() >= 21)) {
            LocalDate day = local.getHour() < 8 ? local.toLocalDate() : local.toLocalDate().plusDays(1);
            local = day.atTime(hour, 0);
        }
        return toServerTime(local);
    }

    /** Días del mes de las esperas por calendario; null si la unidad es de tiempo (segundos…días). */
    static int[] monthDaysOf(String unit) {
        return switch (unit) {
            case "DIA_15" -> new int[]{15};
            case "DIA_30" -> new int[]{30};
            case "QUINCENA" -> new int[]{15, 30};
            default -> null;
        };
    }

    /** Primer día desde {@code from} que cae en alguno de esos días del mes; el 30 es el último día en febrero. */
    static LocalDate nextMonthDay(LocalDate from, int... monthDays) {
        for (LocalDate d = from; ; d = d.plusDays(1)) {
            for (int day : monthDays) {
                if (d.getDayOfMonth() == Math.min(day, d.lengthOfMonth())) {
                    return d;
                }
            }
        }
    }

    private static LocalDateTime toServerTime(LocalDateTime guatemala) {
        return guatemala.atZone(GuatemalaDateTime.ZONE).withZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
    }

    /**
     * El público no se mezcla: la oferta sigue al público de lo que compró (una billetera de dama no lleva a un cincho de
     * caballero, aunque la categoría diga «CABALLERO Y DAMA»), al público de la regla si tiene uno y al del producto ofrecido.
     */
    private static boolean audienceOk(Map<String, Object> rule, Map<String, Object> item, String targetAudience) {
        String itemAudience = WaAudience.of((String) item.get("audience_category"), Boolean.TRUE.equals(item.get("cincho_for_kids")));
        String ruleAudience = (String) rule.get("source_audience");
        return WaAudience.compatible(itemAudience, targetAudience)
                && WaAudience.compatible(ruleAudience, itemAudience)
                && WaAudience.compatible(ruleAudience, targetAudience);
    }

    /**
     * Cómo se nombra la categoría en la oferta: «BILLETERAS PARA CABALLERO Y DAMA» + DAMA → «Billeteras para dama». El
     * público es el de lo que compró (o el de la regla); si es unisex o no se sabe, va solo la categoría.
     */
    static String categoryOffer(String categoryName, String audience) {
        String base = categoryName == null ? "" : categoryName.trim().replaceAll("(?i)\\s+PARA\\s+.*$", "");
        String label = base.isBlank() ? "Más productos" : niceProduct(base);
        if (audience == null || "UNISEX".equals(audience)) {
            return label;
        }
        return label + " para " + WaAudience.label(audience).toLowerCase(Locale.ROOT);
    }

    /**
     * Revisa que en la categoría haya algo para ofrecer: de lo que el bot puede ofrecer, que no haya comprado ya y que combine con el
     * público de lo comprado y de la regla. Primero el del mismo público, luego el más vendido en kioscos (90 días).
     */
    private Map<String, Object> pickFromCategory(Long categoryId, Map<String, Object> rule, Map<String, Object> item,
                                                 Set<Long> boughtProducts) {
        String itemAudience = WaAudience.of((String) item.get("audience_category"), Boolean.TRUE.equals(item.get("cincho_for_kids")));
        String ruleAudience = (String) rule.get("source_audience");
        if (!WaAudience.compatible(ruleAudience, itemAudience)) {
            return null;
        }
        String wanted = itemAudience != null && !"UNISEX".equals(itemAudience) ? itemAudience : ruleAudience;
        List<Map<String, Object>> candidates = jdbc.queryForList(
                "SELECT p.id, p.name, p.sale_price, p.audience_category, COALESCE(p.cincho_for_kids, false) AS kids "
                        + "FROM product p WHERE p.category_id = ? AND " + botRules.compiled().active() + " "
                        + "ORDER BY COALESCE((SELECT SUM(i.quantity) FROM kiosk_sale_item i JOIN kiosk_sale s ON s.id = i.kiosk_sale_id "
                        + "WHERE i.product_id = p.id AND s.sale_date >= CURRENT_DATE - 90), 0) DESC, p.name LIMIT 500", categoryId);
        Map<String, Object> fallback = null;
        for (Map<String, Object> c : candidates) {
            if (boughtProducts.contains(((Number) c.get("id")).longValue())) {
                continue;
            }
            String audience = WaAudience.of((String) c.get("audience_category"), Boolean.TRUE.equals(c.get("kids")));
            if (!WaAudience.compatible(itemAudience, audience) || !WaAudience.compatible(ruleAudience, audience)) {
                continue;
            }
            if (wanted == null || wanted.equals(audience)) {
                // Público que se nombra en la oferta: el de lo que compró (o el de la regla), solo si hay algo así.
                c.put("offer_audience", wanted);
                return c;
            }
            if (fallback == null) {
                fallback = c;
            }
        }
        return fallback;
    }

    private static boolean ruleMatches(Map<String, Object> rule, Map<String, Object> item) {
        Object srcProduct = rule.get("source_product_id");
        Object srcCategory = rule.get("source_category_id");
        long productId = ((Number) item.get("product_id")).longValue();
        Object category = item.get("category_id");
        if (srcProduct instanceof Number p) {
            return p.longValue() == productId;
        }
        if (srcCategory instanceof Number c) {
            return category instanceof Number ic && ic.longValue() == c.longValue();
        }
        return true; // regla sin origen = aplica a cualquier compra
    }

    // ------------------------------------------------------------------ consultas

    private boolean kioskAllowed(Map<String, Object> sale) {
        return sale != null && settings.kioskAllowed(sale.get("kiosk_location_id") instanceof Number n ? n.longValue() : null);
    }

    private Map<String, Object> saleHeader(Long saleId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT s.id, s.sale_number, s.sale_date, s.customer_name, s.customer_tax_id, s.total_amount, s.phone, s.test_sale, "
                        + "s.fel_status, s.fel_uuid, s.fel_serie, s.fel_numero, s.kiosk_location_id, l.code AS kiosk_code, l.name AS kiosk_name "
                        + "FROM kiosk_sale s LEFT JOIN locations l ON l.id = s.kiosk_location_id WHERE s.id = ?", saleId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    List<Map<String, Object>> saleItems(Long saleId) {
        return jdbc.queryForList(
                "SELECT i.product_id, i.product_name, i.color_name, i.quantity, i.line_total, p.category_id, "
                        + "p.audience_category, COALESCE(p.cincho_for_kids, false) AS cincho_for_kids, "
                        + "c.code AS category_code, c.name AS category_name "
                        + "FROM kiosk_sale_item i LEFT JOIN product p ON p.id = i.product_id "
                        + "LEFT JOIN product_category c ON c.id = p.category_id WHERE i.kiosk_sale_id = ? ORDER BY i.id",
                saleId);
    }

    // ------------------------------------------------------------------ formato

    static String invoiceLabel(Map<String, Object> sale) {
        Object serie = sale.get("fel_serie");
        Object numero = sale.get("fel_numero");
        if (serie != null && numero != null) {
            return serie + "-" + numero;
        }
        return String.valueOf(sale.get("sale_number"));
    }

    private String warrantyUrl(String token) {
        String base = settings.get(WaSettingsService.PUBLIC_BASE_URL).trim();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return (base.isEmpty() ? "" : base) + "/api/public/whatsapp/garantia/" + token;
    }

    /**
     * Mismo texto que la plantilla factura_garantia (vista previa y respaldo en 24 h). El enlace no va en el texto: sale
     * en el botón «Ver Factura» (en el respaldo, un botón igual).
     */
    private static String previewInvoice(List<String> p, int months) {
        return "¡Hola " + p.get(0) + "! 😊\n"
                + "Gracias por comprar en *Fossiles*.\n\n"
                + "🧾 *Factura:* " + p.get(1) + "\n"
                + "💰 *Total:* " + p.get(2) + "\n"
                + "🛡️ *Garantía hasta:* " + p.get(3) + "\n"
                + "🔑 *Tu código de cliente:* " + p.get(4) + "\n\n"
                + "👉 Mira tu factura y tu garantía aquí. Con tu código reclamas la garantía sin la factura impresa.\n\n"
                + "Guarda este mensaje por si lo necesitas. ¡Que lo disfrutes! 💛";
    }

    /**
     * Nombre para el saludo de los mensajes de kioscos: el primer nombre, o un 👋 si la venta fue a CF sin nombre
     * («¡Hola 👋!» suena mejor que «Hola cliente»).
     */
    static String greetingName(String name) {
        return name == null || name.isBlank() ? "👋" : firstName(name);
    }

    static String cleanName(String preferred, String fallback) {
        String name = preferred != null && !preferred.isBlank() ? preferred : fallback;
        if (name == null || name.isBlank() || name.trim().equalsIgnoreCase("CONSUMIDOR FINAL")) {
            return null;
        }
        return name.trim();
    }

    private static final Set<String> TITLES = Set.of("sr", "sra", "srta", "lic", "licda", "ing", "inga", "dr", "dra", "don", "doña");

    /** Solo el primer nombre y en tipo oración: «MARÍA JOSÉ LÓPEZ» → «María» (salta «Sr.», «Lic.», etc.). */
    static String firstName(String name) {
        if (name == null || name.isBlank()) {
            return "cliente";
        }
        for (String token : name.trim().split("\\s+")) {
            String word = token.replaceAll("[^\\p{L}'-]", "").toLowerCase(Locale.ROOT);
            if (word.isEmpty() || TITLES.contains(word)) {
                continue;
            }
            return Character.toUpperCase(word.charAt(0)) + word.substring(1);
        }
        return "cliente";
    }

    private static final Set<String> SMALL_WORDS = Set.of("de", "del", "con", "y", "para", "en", "la", "el", "los", "las",
            "a", "sin", "por");

    /** Nombre de producto legible: «CINCHO DE NIÑO REVERSIBLE T.30» → «Cincho de Niño Reversible». */
    static String niceProduct(String productName) {
        if (productName == null || productName.isBlank()) {
            return "tu producto";
        }
        String clean = productName.replaceAll("\\s+T\\.\\S+$", "").trim();
        StringBuilder out = new StringBuilder();
        for (String token : clean.split("\\s+")) {
            String word = token.toLowerCase(Locale.ROOT);
            boolean first = out.length() == 0;
            if (!first) {
                out.append(' ');
            }
            if (!first && SMALL_WORDS.contains(word)) {
                out.append(word);
            } else if (word.matches(".*\\d.*") || word.contains("-")) {
                out.append(token); // códigos y medidas como vienen
            } else {
                out.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
            }
        }
        return out.toString();
    }

    static String money(BigDecimal value) {
        if (value == null) {
            return "Q 0.00";
        }
        return "Q " + String.format("%,.2f", value.setScale(2, RoundingMode.HALF_UP));
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            return "[]";
        }
    }

    private static String newToken() {
        byte[] bytes = new byte[18];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }
}
