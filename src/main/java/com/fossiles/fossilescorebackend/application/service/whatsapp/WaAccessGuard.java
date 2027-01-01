package com.fossiles.fossilescorebackend.application.service.whatsapp;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.PermissionEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.RoleEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.UserEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.UserRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * Permisos del módulo WhatsApp / Chatbot. ADMIN siempre pasa.
 * VER: conversaciones, campañas, bitácora. EDITAR: configuración, tokens, campañas, reglas.
 */
@Component
@RequiredArgsConstructor
public class WaAccessGuard {

    public static final String PERM_VIEW = "MARKETING.WHATSAPP.VER";
    public static final String PERM_EDIT = "MARKETING.WHATSAPP.EDITAR";

    private final SecurityUtil securityUtil;
    private final UserRepository userRepository;

    public void assertCanView() throws BusinessException {
        require(PERM_VIEW, PERM_EDIT, "No tiene permiso para ver el módulo de WhatsApp.");
    }

    public void assertCanEdit() throws BusinessException {
        require(PERM_EDIT, PERM_EDIT, "No tiene permiso para configurar WhatsApp / chatbot.");
    }

    public Long currentUserId() {
        return securityUtil.getCurrentUserId();
    }

    private void require(String permission, String alsoAccepted, String message) throws BusinessException {
        Long userId = securityUtil.getCurrentUserId();
        UserEntity user = userId == null ? null : userRepository.findById(userId).orElse(null);
        if (user == null || user.getRoles() == null) {
            throw new BusinessException(message);
        }
        for (RoleEntity role : user.getRoles()) {
            if (role == null) {
                continue;
            }
            if (normalize(role.getName()).contains("ADMIN")) {
                return;
            }
            if (role.getPermissions() == null) {
                continue;
            }
            for (PermissionEntity p : role.getPermissions()) {
                if (p != null && (permission.equals(p.getCode()) || alsoAccepted.equals(p.getCode()))) {
                    return;
                }
            }
        }
        throw new BusinessException(message);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT).replace("_", "").replace("-", "").replace(" ", "");
    }
}
