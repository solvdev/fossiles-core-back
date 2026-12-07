package com.fossiles.fossilescorebackend.application.service.costing;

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
 * Permisos del costeo. ADMIN (rol cuyo nombre contenga "ADMIN") pasa siempre. Ver: COSTOS.PRODUCTOS.VER o EDITAR;
 * el costo de lo vendido de kioscos también lo ve quien tiene KIOSCOS.FINANZAS.VER.
 */
@Component
@RequiredArgsConstructor
public class ProductCostingAccessGuard {

    public static final String PERM_VIEW = "COSTOS.PRODUCTOS.VER";
    public static final String PERM_EDIT = "COSTOS.PRODUCTOS.EDITAR";
    public static final String PERM_KIOSK_FINANCE = "KIOSCOS.FINANZAS.VER";

    private final SecurityUtil securityUtil;
    private final UserRepository userRepository;

    public void assertCanView() throws BusinessException {
        require("No tiene permiso para ver los costos de productos.", PERM_VIEW, PERM_EDIT);
    }

    public void assertCanEdit() throws BusinessException {
        require("No tiene permiso para editar costos de productos.", PERM_EDIT);
    }

    public void assertCanViewCostOfSales() throws BusinessException {
        require("No tiene permiso para ver el costo de lo vendido.", PERM_VIEW, PERM_EDIT, PERM_KIOSK_FINANCE);
    }

    public Long currentUserId() {
        return securityUtil.getCurrentUserId();
    }

    private void require(String message, String... permissions) throws BusinessException {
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
                if (p == null) {
                    continue;
                }
                for (String code : permissions) {
                    if (code.equals(p.getCode())) {
                        return;
                    }
                }
            }
        }
        throw new BusinessException(message);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT).replace("_", "").replace("-", "").replace(" ", "");
    }
}
