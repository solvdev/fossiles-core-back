package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.UserEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.UserRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.GuatemalaDateTime;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDate;

import java.util.List;
import java.util.Map;

/**
 * Reclamos de garantía (POS > Garantías). Cualquier kiosco puede registrar el reclamo de una venta de cualquier otro:
 * queda quién lo atendió, dónde, por qué y si se aceptó, para que un segundo reclamo de la misma compra se vea.
 */
@Service
@RequiredArgsConstructor
public class WaWarrantyClaimService {

    public static final String ACCEPTED = "ACEPTADA";
    public static final String REJECTED = "RECHAZADA";

    private final JdbcTemplate jdbc;
    private final SecurityUtil securityUtil;
    private final UserRepository userRepository;

    private volatile boolean readyCache;

    /** ¿Ya existe wa_warranty_claim (script 07)? Sin ella Garantías sigue igual, solo sin reclamos. */
    public boolean ready() {
        if (readyCache) {
            return true;
        }
        try {
            Boolean exists = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM information_schema.tables "
                    + "WHERE table_name = 'wa_warranty_claim')", Boolean.class);
            readyCache = Boolean.TRUE.equals(exists);
        } catch (Exception ex) {
            return false;
        }
        return readyCache;
    }

    /** Reclamos de una garantía, del más reciente al más viejo. */
    public List<Map<String, Object>> forWarranty(long warrantyId) {
        if (!ready()) {
            return List.of();
        }
        return jdbc.queryForList("SELECT id, outcome, reason, product_name, kiosk_name, created_by_name, created_at "
                + "FROM wa_warranty_claim WHERE warranty_id = ? ORDER BY id DESC", warrantyId);
    }

    @Transactional
    public List<Map<String, Object>> register(long warrantyId, Map<String, Object> body) throws BusinessException {
        if (!ready()) {
            throw new BusinessException("Falta activar los reclamos de garantía en el sistema. Avisa a soporte.");
        }
        String outcome = text(body, "outcome", 20);
        String reason = text(body, "reason", 500);
        String product = text(body, "productName", 250);
        if (!ACCEPTED.equals(outcome) && !REJECTED.equals(outcome)) {
            throw new BusinessException("Indica si la garantía se aceptó o no aplica.");
        }
        if (reason == null || reason.length() < 5) {
            throw new BusinessException("Escribe qué le pasó al producto (mínimo 5 letras).");
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT status, ends_on FROM wa_warranty WHERE id = ?", warrantyId);
        if (rows.isEmpty()) {
            throw new BusinessException("No se encontró esa garantía.");
        }
        if (ACCEPTED.equals(outcome)) {
            String status = String.valueOf(rows.get(0).get("status"));
            LocalDate ends = rows.get(0).get("ends_on") instanceof java.sql.Date d ? d.toLocalDate() : null;
            if (!"ACTIVA".equals(status) || ends == null || GuatemalaDateTime.today().isAfter(ends)) {
                throw new BusinessException("Esa garantía no está vigente: solo se puede registrar como «No aplica».");
            }
        }
        Long kioskId = body.get("kioskLocationId") instanceof Number n ? Long.valueOf(n.longValue())
                : parseLong(body.get("kioskLocationId"));
        String kioskName = null;
        if (kioskId != null) {
            List<String> names = jdbc.queryForList("SELECT name FROM locations WHERE id = ?", String.class, kioskId);
            if (names.isEmpty()) {
                throw new BusinessException("No se encontró el kiosco que atiende el reclamo.");
            }
            kioskName = names.get(0);
        }
        Long userId = securityUtil.getCurrentUserId();
        UserEntity user = userId == null ? null : userRepository.findById(userId).orElse(null);
        String userName = user == null ? null
                : ((user.getFirstName() == null ? "" : user.getFirstName()) + " "
                + (user.getLastName() == null ? "" : user.getLastName())).trim();
        jdbc.update("INSERT INTO wa_warranty_claim (warranty_id, outcome, reason, product_name, kiosk_location_id, "
                        + "kiosk_name, created_by, created_by_name, created_at) VALUES (?,?,?,?,?,?,?,?,?)",
                warrantyId, outcome, reason, product, kioskId, kioskName, userId,
                userName == null || userName.isBlank() ? null : userName, Timestamp.valueOf(GuatemalaDateTime.now()));
        return forWarranty(warrantyId);
    }

    private static String text(Map<String, Object> body, String key, int max) {
        Object v = body == null ? null : body.get(key);
        if (v == null) {
            return null;
        }
        String s = v.toString().trim();
        return s.isEmpty() ? null : s.length() > max ? s.substring(0, max) : s;
    }

    private static Long parseLong(Object v) {
        try {
            return v == null || v.toString().isBlank() ? null : Long.valueOf(v.toString().trim());
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
