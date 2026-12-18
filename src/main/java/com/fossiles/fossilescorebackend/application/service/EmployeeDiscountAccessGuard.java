package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.exception.BusinessException;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.PermissionEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.RoleEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.UserEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.UserRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Locale;

/** Contabilidad > Descuentos: ver o escribir los descuentos a empleados. Administración siempre puede. */
@Component
@RequiredArgsConstructor
public class EmployeeDiscountAccessGuard {

    public static final String PERM_VIEW = "CONTABILIDAD.DESCUENTOS.VER";
    public static final String PERM_EDIT = "CONTABILIDAD.DESCUENTOS.EDITAR";

    private final SecurityUtil securityUtil;
    private final UserRepository userRepository;

    public void assertCanView() throws BusinessException {
        UserEntity user = currentUser();
        if (!(isAdmin(user) || hasPermission(user, PERM_VIEW) || hasPermission(user, PERM_EDIT))) {
            throw new BusinessException("No tiene permiso para ver los descuentos a empleados.");
        }
    }

    /** Devuelve quien escribe (para guardar quién lo hizo). */
    public Long assertCanEdit() throws BusinessException {
        UserEntity user = currentUser();
        if (!(isAdmin(user) || hasPermission(user, PERM_EDIT))) {
            throw new BusinessException("No tiene permiso para agregar, cambiar o borrar descuentos.");
        }
        return user.getId();
    }

    public boolean canEdit() {
        try {
            assertCanEdit();
            return true;
        } catch (BusinessException e) {
            return false;
        }
    }

    public Long currentUserId() throws BusinessException {
        return currentUser().getId();
    }

    private UserEntity currentUser() throws BusinessException {
        Long userId = securityUtil.getCurrentUserId();
        UserEntity user = userId == null ? null : userRepository.findById(userId).orElse(null);
        if (user == null) {
            throw new BusinessException("No se pudo identificar el usuario autenticado.");
        }
        return user;
    }

    private boolean isAdmin(UserEntity user) {
        if (user.getRoles() == null) {
            return false;
        }
        for (RoleEntity role : user.getRoles()) {
            if (role != null && role.getName() != null
                    && role.getName().toUpperCase(Locale.ROOT).contains("ADMIN")) {
                return true;
            }
        }
        return false;
    }

    private boolean hasPermission(UserEntity user, String code) {
        if (user.getRoles() == null) {
            return false;
        }
        for (RoleEntity role : user.getRoles()) {
            if (role == null || role.getPermissions() == null) {
                continue;
            }
            for (PermissionEntity permission : role.getPermissions()) {
                if (permission != null && code.equals(permission.getCode())) {
                    return true;
                }
            }
        }
        return false;
    }
}
