package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Cola de salida de WhatsApp. Cada 30 s toma los mensajes EN_COLA vencidos y los manda según el modo:
 * <ul>
 *   <li>OFF: no toca nada (la cola espera; se ve en la bitácora).</li>
 *   <li>TEST: solo manda a los números de prueba; el resto queda OMITIDO. Es el modo para fosstest, que tiene
 *   clientes reales copiados de producción.</li>
 *   <li>LIVE: manda a todos.</li>
 * </ul>
 * Remarketing y campañas solo salen a contactos con permiso (opt-in) vigente.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WaDispatchService {

    private static final int BATCH = 25;
    private static final int INVOICE_EXPIRY_DAYS = 3;

    private final JdbcTemplate jdbc;
    private final WaSettingsService settings;
    private final WaStore store;
    private final WhatsAppCloudClient client;
    private final WaCampaignService campaignService;
    private final ObjectMapper objectMapper;
    private final PlatformTransactionManager transactionManager;

    /**
     * Tareas del bot y de los avisos (WhatsApp, correos de la tienda). Con el bot en su propio proceso, el del ERP
     * arranca con APP_JOBS_BOT=false para que no se manden dos veces. Por defecto encendidas: un solo proceso hace todo.
     */
    @org.springframework.beans.factory.annotation.Value("${app.jobs.bot:true}")
    private boolean botJobs = true;

    @Scheduled(fixedDelay = 30_000, initialDelay = 60_000)
    public void tick() {
        if (!botJobs) {
            return;
        }
        if (!settings.tablesReady()) {
            return;
        }
        try {
            campaignService.launchDueCampaigns();
        } catch (Exception ex) {
            log.warn("WhatsApp: error lanzando campañas programadas: {}", ex.getMessage());
        }
        if ("OFF".equals(settings.sendMode())) {
            return;
        }
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> dispatchBatch());
        } catch (Exception ex) {
            log.warn("WhatsApp: error en la cola de envío: {}", ex.getMessage());
        }
    }

    /** Envía un lote. Público para el botón «Procesar cola ahora». Devuelve cuántos tomó. */
    public int dispatchBatch() {
        jdbc.update("UPDATE wa_message SET status = 'OMITIDO', error = 'Vencido: más de " + INVOICE_EXPIRY_DAYS
                        + " días en cola' WHERE status = 'EN_COLA' AND purpose = ? AND scheduled_at < ?",
                WaStore.P_INVOICE, Timestamp.valueOf(LocalDateTime.now().minusDays(INVOICE_EXPIRY_DAYS)));
        String mode = settings.sendMode();
        if ("OFF".equals(mode)) {
            return 0;
        }
        Set<String> testPhones = testPhones();
        List<Map<String, Object>> due = store.lockDue(BATCH);
        for (Map<String, Object> msg : due) {
            long id = ((Number) msg.get("id")).longValue();
            String phone = (String) msg.get("phone");
            String purpose = (String) msg.get("purpose");
            if (store.isBlocked(phone)) {
                store.markSkipped(id, "Contacto bloqueado");
                continue;
            }
            if ("TEST".equals(mode) && !testPhones.contains(phone)) {
                store.markSkipped(id, "Modo prueba: " + WaPhone.pretty(phone) + " no está en los números de prueba");
                continue;
            }
            if ((WaStore.P_CROSS_SELL.equals(purpose) || WaStore.P_CAMPAIGN.equals(purpose)
                    || WaStore.P_BIRTHDAY.equals(purpose)) && !hasOptIn(msg.get("contact_id"))) {
                store.markSkipped(id, "Sin permiso del cliente para mensajes promocionales");
                continue;
            }
            WhatsAppCloudClient.SendResult result = send(msg);
            if (!result.ok() && !WaMetaErrors.permanent(result.error()) && canFallBackToText(msg)) {
                // Plantilla aún sin aprobar (o rechazada): si el cliente escribió en las últimas 24 h, Meta deja mandar
                // el mismo contenido como mensaje normal. Sirve para probar antes de que aprueben la plantilla.
                String buttonUrl = buttonUrlOf(msg);
                WhatsAppCloudClient.SendResult text = buttonUrl == null
                        ? client.sendText(phoneNumberIdFor((String) msg.get("channel")), phone, (String) msg.get("body"))
                        : client.sendCtaUrl(phoneNumberIdFor((String) msg.get("channel")), phone,
                                (String) msg.get("body"), "Ver factura", buttonUrl);
                if (text.ok()) {
                    store.markSent(id, text.messageId());
                    jdbc.update("UPDATE wa_message SET msg_type = 'TEXT', error = ? WHERE id = ?",
                            trimNote("Enviado como texto (ventana de 24 h); la plantilla falló: " + result.error()), id);
                    continue;
                }
                result = new WhatsAppCloudClient.SendResult(false, null,
                        result.error() + " · Como texto también falló: " + text.error());
            }
            if (result.ok()) {
                store.markSent(id, result.messageId());
            } else {
                store.markFailed(id, WaMetaErrors.forStorage(result.error()));
                if (WaMetaErrors.undeliverable(result.error()) && msg.get("contact_id") instanceof Number contactId) {
                    store.addTag(contactId.longValue(), WaMetaErrors.TAG_NO_WHATSAPP);
                }
            }
        }
        return due.size();
    }

    private WhatsAppCloudClient.SendResult send(Map<String, Object> msg) {
        String phoneNumberId = phoneNumberIdFor((String) msg.get("channel"));
        String to = (String) msg.get("phone");
        if ("TEMPLATE".equals(msg.get("msg_type"))) {
            List<String> params = List.of();
            Object raw = msg.get("template_params");
            if (raw != null && !raw.toString().isBlank()) {
                try {
                    params = objectMapper.readValue(raw.toString(), new TypeReference<List<String>>() {
                    });
                } catch (Exception ex) {
                    return new WhatsAppCloudClient.SendResult(false, null, "Parámetros de plantilla inválidos");
                }
            }
            String template = (String) msg.get("template_name");
            if (template == null || template.isBlank()) {
                return new WhatsAppCloudClient.SendResult(false, null, "Falta el nombre de la plantilla aprobada en Meta");
            }
            return client.sendTemplate(phoneNumberId, to, template, (String) msg.get("template_lang"), params);
        }
        if (WaStore.T_IMAGE.equals(msg.get("msg_type"))) {
            return client.sendImage(phoneNumberId, to, (String) msg.get("template_params"), (String) msg.get("body"));
        }
        return client.sendText(phoneNumberId, to, (String) msg.get("body"));
    }

    /** Kioscos salen por el número de kioscos; venta en línea por el número/PBX de venta en línea. */
    public String phoneNumberIdFor(String channel) {
        String kiosk = settings.get(WaSettingsService.KIOSK_PHONE_NUMBER_ID).trim();
        String online = settings.get(WaSettingsService.ONLINE_PHONE_NUMBER_ID).trim();
        if (WaStore.CH_VENTA_LINEA.equals(channel)) {
            return online.isEmpty() ? kiosk : online;
        }
        return kiosk.isEmpty() ? online : kiosk;
    }

    /** ¿Puede salir un mensaje a este número con el modo actual? (para respuestas del bot y del asesor). */
    public String blockReason(String phone) {
        if (store.isBlocked(phone)) {
            return "Contacto bloqueado";
        }
        String mode = settings.sendMode();
        if ("OFF".equals(mode)) {
            return "Envío apagado (modo OFF)";
        }
        if ("TEST".equals(mode) && !testPhones().contains(phone)) {
            return "Modo prueba: el número no está en la lista de prueba";
        }
        return null;
    }

    /** ¿El bot atiende a este número? Con «solo números de prueba» encendido, únicamente a los de la lista. */
    public boolean botAllowed(String phone) {
        return !settings.getBool(WaSettingsService.AI_TEST_ONLY) || testPhones().contains(phone);
    }

    Set<String> testPhones() {
        Set<String> set = new HashSet<>();
        for (String p : settings.get(WaSettingsService.TEST_PHONES).split("[,;\\s]+")) {
            String token = p.trim().toLowerCase(java.util.Locale.ROOT);
            if (WaSocialClient.isSocial(token) && token.length() > 3) {
                set.add(token); // cliente de prueba de Facebook / Instagram (el id sale en Conversaciones)
                continue;
            }
            String n = WaPhone.normalize(p);
            if (n != null) {
                set.add(n);
            }
        }
        return set;
    }

    /**
     * Respaldo de plantillas: el cliente le escribió al negocio hace menos de 24 h (ventana de atención de Meta),
     * así que se puede mandar texto libre. Solo si el mensaje tiene texto de vista previa.
     */
    private boolean canFallBackToText(Map<String, Object> msg) {
        if (!"TEMPLATE".equals(msg.get("msg_type")) || !(msg.get("contact_id") instanceof Number contactId)) {
            return false;
        }
        Object body = msg.get("body");
        if (body == null || body.toString().isBlank()) {
            return false;
        }
        Integer open = jdbc.queryForObject("SELECT COUNT(*) FROM wa_contact WHERE id = ? AND last_inbound_at > ?",
                Integer.class, contactId.longValue(), Timestamp.valueOf(LocalDateTime.now().minusHours(23).minusMinutes(50)));
        return open != null && open > 0;
    }

    /** URL del botón de la plantilla (parámetro {@code BTN:…}), o null si la plantilla no lleva botón. */
    private String buttonUrlOf(Map<String, Object> msg) {
        Object raw = msg.get("template_params");
        if (raw == null || raw.toString().isBlank()) {
            return null;
        }
        try {
            List<String> params = objectMapper.readValue(raw.toString(), new TypeReference<List<String>>() {
            });
            return params.stream().filter(WhatsAppCloudClient::isButtonParam)
                    .map(WhatsAppCloudClient::buttonUrl).findFirst().orElse(null);
        } catch (Exception ex) {
            return null;
        }
    }

    private static String trimNote(String note) {
        return note.length() > 900 ? note.substring(0, 900) : note;
    }

    private boolean hasOptIn(Object contactId) {
        if (!(contactId instanceof Number n)) {
            return false;
        }
        Boolean ok = jdbc.queryForObject("SELECT opt_in AND opt_out_at IS NULL FROM wa_contact WHERE id = ?",
                Boolean.class, n.longValue());
        return Boolean.TRUE.equals(ok);
    }
}
