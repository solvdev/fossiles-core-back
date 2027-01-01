package com.fossiles.fossilescorebackend.application.service;

import com.fossiles.fossilescorebackend.application.dto.response.PayrollAccessResponse;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.PermissionEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.RoleEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.entity.UserEntity;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.UserRepository;
import com.fossiles.fossilescorebackend.infrastructure.persistence.repository.PayrollUserSectionRepository;
import com.fossiles.fossilescorebackend.infrastructure.util.SecurityUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;

/**
 * Las secciones de Corridas se asignan por cuenta. Las acciones de liquidación conservan además
 * sus permisos anteriores. Los demás módulos mantienen sus propias reglas.
 */
@Component
@RequiredArgsConstructor
public class PayrollAccessGuard {

    public static final String PERM_RUNS_VIEW = "PLANILLA.CORRIDAS.VER";
    public static final String PERM_RUNS_CREATE = "PLANILLA.CORRIDAS.CREAR";
    public static final String PERM_RUNS_APPROVE = "PLANILLA.CORRIDAS.APROBAR";
    public static final String PERM_CHARGES_VIEW = "PLANILLA.CARGOS.VER";
    public static final String PERM_CHARGES_EDIT = "PLANILLA.CARGOS.EDITAR";
    public static final String PERM_CHARGES_CREATE = "PLANILLA.CARGOS.CREAR";
    public static final String PERM_INCIDENTS_PLANT = "PLANILLA.NOVEDADES.PLANTA";
    public static final String PERM_INCIDENTS_KIOSKS = "PLANILLA.NOVEDADES.KIOSCOS";
    public static final String PERM_INCIDENTS_ADMIN = "PLANILLA.NOVEDADES.ADMINISTRACION";
    private static final java.util.Set<String> FULL_ACCESS = java.util.Set.of("ADMIN_FULL_ACCESS", "SUPER_ADMIN");

    private final SecurityUtil securityUtil;
    private final UserRepository userRepository;
    private final PayrollUserSectionRepository userSections;

    private Set<String> runSections() {
        Long userId = currentUserId();
        return userId == null ? Set.of() : userSections.findGroups(userId);
    }

    public PayrollAccessResponse access() {
        Set<String> groups = runSections();
        boolean assigned = !groups.isEmpty();
        return new PayrollAccessResponse(groups, assigned, assigned && allowed(PERM_RUNS_APPROVE),
                assigned && canViewSalaries(), assigned && allowed(PERM_RUNS_CREATE));
    }

    public Set<String> requireRunSections() {
        Set<String> groups = runSections();
        if (groups.isEmpty()) throw new AccessDeniedException("No tiene secciones de planilla asignadas.");
        return groups;
    }

    public void assertCanViewRuns() {
        require("No tiene permiso para ver la planilla.", PERM_RUNS_VIEW, PERM_RUNS_CREATE, PERM_RUNS_APPROVE);
    }

    public void assertCanCreateRuns() {
        require("No tiene permiso para preparar planillas.", PERM_RUNS_CREATE);
    }

    /** Aprobar, registrar el pago y anular. */
    public void assertCanApproveRuns() {
        require("No tiene permiso para aprobar, pagar o anular planillas.", PERM_RUNS_APPROVE);
    }

    public void assertCanViewCharges() {
        require("No tiene permiso para ver los cargos a colaboradores.", PERM_CHARGES_VIEW, PERM_CHARGES_EDIT);
    }

    public void assertCanEditCharges() {
        require("No tiene permiso para decidir cómo se liquidan los cargos a colaboradores.", PERM_CHARGES_EDIT);
    }

    public void assertCanCreateCharges() {
        require("No tiene permiso para registrar cargos a colaboradores.", PERM_CHARGES_CREATE);
    }

    /**
     * Secciones de las que el usuario puede registrar novedades: planta (jefe de producción), kioscos (supervisoras) y
     * administración sin kioscos (Contabilidad). Un administrador tiene las tres.
     */
    public java.util.Set<String> incidentSections() {
        java.util.Set<String> sections = new java.util.LinkedHashSet<>();
        if (allowed(PERM_INCIDENTS_PLANT)) sections.add("PLANTA");
        if (allowed(PERM_INCIDENTS_KIOSKS)) sections.add("KIOSCOS");
        if (allowed(PERM_INCIDENTS_ADMIN)) sections.add("ADMINISTRACION");
        return sections;
    }

    /** Administrador (o acceso total): ve las novedades de todos los kioscos, no solo de los que supervisa. */
    public boolean isAdministrator() {
        Long userId = securityUtil.getCurrentUserId();
        UserEntity user = userId == null ? null : userRepository.findById(userId).orElse(null);
        if (user == null || user.getRoles() == null) {
            return false;
        }
        for (RoleEntity role : user.getRoles()) {
            if (role == null) continue;
            if (normalizeRole(role.getName()).contains("ADMIN")) return true;
            if (role.getPermissions() != null && role.getPermissions().stream()
                    .anyMatch(p -> p != null && p.getCode() != null && FULL_ACCESS.contains(p.getCode()))) {
                return true;
            }
        }
        return false;
    }

    /** Las asignaciones para preparar corridas no otorgan permisos salariales en otros módulos. */
    public boolean canViewSalaries() {
        return allowed(PERM_RUNS_VIEW, PERM_RUNS_CREATE, PERM_RUNS_APPROVE);
    }

    public Long currentUserId() {
        return securityUtil.getCurrentUserId();
    }

    private void require(String message, String... permissionCodes) {
        if (!allowed(permissionCodes)) {
            throw new AccessDeniedException(message);
        }
    }

    private boolean allowed(String... permissionCodes) {
        Long userId = securityUtil.getCurrentUserId();
        UserEntity user = userId == null ? null : userRepository.findById(userId).orElse(null);
        if (user == null || user.getRoles() == null) {
            return false;
        }
        for (RoleEntity role : user.getRoles()) {
            if (role == null) {
                continue;
            }
            if (normalizeRole(role.getName()).contains("ADMIN")) {
                return true;
            }
            if (role.getPermissions() == null) {
                continue;
            }
            for (PermissionEntity permission : role.getPermissions()) {
                if (permission == null || permission.getCode() == null) {
                    continue;
                }
                // Igual que el menú del frontend: estos dos permisos abren todo.
                if (FULL_ACCESS.contains(permission.getCode())) {
                    return true;
                }
                for (String code : permissionCodes) {
                    if (code.equals(permission.getCode())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String normalizeRole(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT)
                .replace("_", "").replace("-", "").replace(" ", "");
    }
}
