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

/**
 * Partidas contables manuales y catálogo de cuentas: administración y quien tenga los permisos de Contabilidad >
 * Partidas. Los {@code @PreAuthorize} no están activos en este backend, por eso el servicio llama a {@code assertCan*}.
 */
@Component
@RequiredArgsConstructor
public class ManualJournalAccessGuard {

    public static final String PERM_VIEW = "CONTABILIDAD.PARTIDAS.VER";
    public static final String PERM_CREATE = "CONTABILIDAD.PARTIDAS.CREAR";
    public static final String PERM_VOID = "CONTABILIDAD.PARTIDAS.ANULAR";

    private final SecurityUtil securityUtil;
    private final UserRepository userRepository;

    public void assertCanView() throws BusinessException {
        UserEntity user = currentUser();
        if (!(isAdmin(user) || hasPermission(user, PERM_VIEW) || hasPermission(user, PERM_CREATE)
                || hasPermission(user, PERM_VOID))) {
            throw new BusinessException("No tiene permiso para ver las partidas contables.");
        }
    }

    /** Devuelve el id del usuario (para guardar quién lo hizo). */
    public Long assertCanCreate() throws BusinessException {
        UserEntity user = currentUser();
        if (!(isAdmin(user) || hasPermission(user, PERM_CREATE))) {
            throw new BusinessException("No tiene permiso para registrar partidas ni cambiar el catálogo de cuentas.");
        }
        return user.getId();
    }

    public Long assertCanVoid() throws BusinessException {
        UserEntity user = currentUser();
        if (!(isAdmin(user) || hasPermission(user, PERM_VOID))) {
            throw new BusinessException("No tiene permiso para anular partidas contables.");
        }
        return user.getId();
    }

    public boolean canCreate() throws BusinessException {
        UserEntity user = currentUser();
        return isAdmin(user) || hasPermission(user, PERM_CREATE);
    }

    public boolean canVoid() throws BusinessException {
        UserEntity user = currentUser();
        return isAdmin(user) || hasPermission(user, PERM_VOID);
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
            if (role != null && role.getName() != null && role.getName().toUpperCase(Locale.ROOT).contains("ADMIN")) {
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
