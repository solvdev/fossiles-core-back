package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Saludo de cumpleaños con descuento. El primer día en que vale el descuento (cumpleaños menos «días antes»), a
 * partir de la hora configurada, cada cliente con permiso de ofertas recibe la plantilla con su código. El descuento
 * lo cobra la encargada en el kiosco ingresando ese código ({@link WaCustomerCodeService}).
 * <p>Solo se saluda a quien tiene un código activo (hizo una compra con celular): sin código no podría cobrarlo.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaBirthdayService {

    private static final String SOURCE = "BIRTHDAY";
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d 'de' MMMM", new Locale("es", "GT"));

    private final JdbcTemplate jdbc;
    private final WaSettingsService settings;
    private final WaStore store;
    private final WaCustomerCodeService codes;
    private final ObjectMapper objectMapper;

    /**
     * Tareas del bot y de los avisos (WhatsApp, correos de la tienda). Con el bot en su propio proceso, el del ERP
     * arranca con APP_JOBS_BOT=false para que no se manden dos veces. Por defecto encendidas: un solo proceso hace todo.
     */
    @org.springframework.beans.factory.annotation.Value("${app.jobs.bot:true}")
    private boolean botJobs = true;

    @Scheduled(fixedDelay = 15 * 60 * 1000L, initialDelay = 3 * 60 * 1000L)
    public void tick() {
        if (!botJobs) {
            return;
        }
        try {
            if (!codes.birthdayEnabled() || "OFF".equals(settings.sendMode())) {
                return;
            }
            if (GuatemalaDateTime.now().getHour() < settings.getInt(WaSettingsService.BIRTHDAY_SEND_HOUR, 9)) {
                return;
            }
            int queued = enqueueToday();
            if (queued > 0) {
                log.info("WhatsApp cumpleaños: {} saludos en cola", queued);
            }
        } catch (Exception ex) {
            log.warn("WhatsApp cumpleaños: no se pudo programar los saludos: {}", ex.getMessage());
        }
    }

    /** Pone en cola el saludo de quienes abren hoy su ventana de descuento. Devuelve cuántos. */
    @Transactional(rollbackFor = Exception.class)
    public int enqueueToday() {
        LocalDate today = GuatemalaDateTime.today();
        int before = Math.max(0, settings.getInt(WaSettingsService.BIRTHDAY_DAYS_BEFORE, 0));
        LocalDate birthday = today.plusDays(before);
        // 29 de febrero: en año no bisiesto se celebra el 28.
        boolean alsoLeapDay = birthday.getMonthValue() == 2 && birthday.getDayOfMonth() == 28 && !birthday.isLeapYear();
        List<Map<String, Object>> contacts = jdbc.queryForList(
                "SELECT c.id, c.phone, c.name, c.birth_day, c.birth_month, "
                        + "(SELECT w.code FROM wa_warranty w WHERE w.contact_id = c.id AND w.status = 'ACTIVA' "
                        + "   AND w.code IS NOT NULL ORDER BY w.id DESC LIMIT 1) AS code "
                        + "FROM wa_contact c WHERE c.birth_month = ? AND (c.birth_day = ? OR (? AND c.birth_day = 29)) "
                        + "AND c.opt_in = TRUE AND c.opt_out_at IS NULL AND c.blocked_at IS NULL "
                        + "AND c.phone NOT LIKE 'fb:%' AND c.phone NOT LIKE 'ig:%' "
                        + "AND NOT EXISTS (SELECT 1 FROM wa_message m WHERE m.contact_id = c.id AND m.purpose = ? "
                        + "   AND m.created_at >= ?) "
                        + "ORDER BY c.id FOR UPDATE OF c SKIP LOCKED",
                birthday.getMonthValue(), birthday.getDayOfMonth(), alsoLeapDay, WaStore.P_BIRTHDAY,
                Timestamp.valueOf(today.minusDays(300).atStartOfDay()));
        int queued = 0;
        for (Map<String, Object> c : contacts) {
            String code = (String) c.get("code");
            if (code == null) {
                continue;
            }
            LocalDate[] window = codes.birthdayWindow(((Number) c.get("birth_day")).intValue(),
                    ((Number) c.get("birth_month")).intValue(), today);
            if (window == null) {
                continue;
            }
            String name = WaKioskRemarketingService.firstName((String) c.get("name"));
            String benefit = codes.birthdayBenefitText();
            String until = window[1].format(DAY);
            List<String> params = List.of(name, benefit, code, until);
            store.enqueue(WaStore.Draft.builder()
                    .contactId(((Number) c.get("id")).longValue()).phone((String) c.get("phone"))
                    .channel(WaStore.CH_KIOSCO).purpose(WaStore.P_BIRTHDAY).msgType("TEMPLATE")
                    .templateName(settings.get(WaSettingsService.BIRTHDAY_TEMPLATE))
                    .templateLang(settings.get(WaSettingsService.BIRTHDAY_TEMPLATE_LANG))
                    .templateParams(json(params))
                    .body("¡Feliz cumpleaños, " + name + "! 🎂🎉\n\n"
                            + "En Fossiles queremos celebrarlo contigo: tienes *" + benefit + "* en tu compra.\n\n"
                            + "🎁 Presenta tu código *" + code + "* en cualquier kiosco Fossiles y la encargada te lo aplica.\n"
                            + "📅 Vale hasta el " + until + ".\n\n"
                            + "¡Que la pases muy bien! 💛")
                    .sourceType(SOURCE).sourceId(((Number) c.get("id")).longValue())
                    .build());
            queued++;
        }
        return queued;
    }

    private String json(List<String> params) {
        try {
            return objectMapper.writeValueAsString(params);
        } catch (Exception ex) {
            return "[]";
        }
    }
}
