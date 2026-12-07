-- Contabilidad > Descuentos: descuentos a empleados (encargadas de kiosco y cualquier otro), escritos a mano.
-- Por los cruces de mercadería el sistema no los calcula.
-- Correr ANTES de desplegar el back de feature/descuentos-conteo. Se puede correr dos veces.
-- Después, cerrar sesión y volver a entrar para ver el menú.
BEGIN;

CREATE TABLE IF NOT EXISTS kiosk_discount (
    id            BIGSERIAL PRIMARY KEY,
    charge_year   INTEGER        NOT NULL,
    charge_month  INTEGER        NOT NULL CHECK (charge_month BETWEEN 1 AND 12),
    charge_half   INTEGER        NOT NULL CHECK (charge_half IN (1, 2)),
    location_id   BIGINT         REFERENCES locations (id),
    kiosk_name    VARCHAR(120)   NOT NULL,              -- kiosco o área (Oficina, Producción, Bodega…)
    role          VARCHAR(60),
    employee_id   BIGINT         REFERENCES employee (id),
    person_name   VARCHAR(150)   NOT NULL,
    concept       VARCHAR(200)   NOT NULL,
    description   VARCHAR(300),
    units         NUMERIC(10, 2),
    unit_price    NUMERIC(12, 2),
    total         NUMERIC(12, 2) NOT NULL,
    observations  TEXT,
    count_id      BIGINT         REFERENCES kiosco_physical_count (id) ON DELETE SET NULL,
    created_by    BIGINT         NOT NULL,
    created_at    TIMESTAMP      NOT NULL DEFAULT NOW(),
    updated_by    BIGINT,
    updated_at    TIMESTAMP
);

-- Por si la tabla ya existía sin la columna (primera versión de este script).
ALTER TABLE kiosk_discount ADD COLUMN IF NOT EXISTS employee_id BIGINT REFERENCES employee (id);

CREATE INDEX IF NOT EXISTS idx_kiosk_discount_quincena ON kiosk_discount (charge_year, charge_month, charge_half, id);

-- Permisos propios del apartado (ADMIN siempre puede).
INSERT INTO permission (code, description, module, action)
SELECT 'CONTABILIDAD.DESCUENTOS.VER', 'Ver los descuentos a empleados por quincena', 'CONTABILIDAD', 'VER'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code = 'CONTABILIDAD.DESCUENTOS.VER');

INSERT INTO permission (code, description, module, action)
SELECT 'CONTABILIDAD.DESCUENTOS.EDITAR', 'Agregar, cambiar y borrar descuentos a empleados', 'CONTABILIDAD', 'EDITAR'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code = 'CONTABILIDAD.DESCUENTOS.EDITAR');

-- Los roles de Contabilidad reciben los dos permisos.
INSERT INTO role_permission (role_id, permission_id)
SELECT r.id, p.id
FROM role r
CROSS JOIN permission p
WHERE upper(r.name) LIKE '%CONTAB%'
  AND p.code IN ('CONTABILIDAD.DESCUENTOS.VER', 'CONTABILIDAD.DESCUENTOS.EDITAR')
  AND NOT EXISTS (SELECT 1 FROM role_permission rp WHERE rp.role_id = r.id AND rp.permission_id = p.id);

-- Quien ya veía o generaba el calendario de conteos los recibe igual (nadie pierde acceso al moverlo).
INSERT INTO role_permission (role_id, permission_id)
SELECT DISTINCT rp.role_id, p.id
FROM role_permission rp
JOIN permission src ON src.id = rp.permission_id
JOIN permission p ON (src.code = 'CONTABILIDAD.CALENDARIO.VER' AND p.code = 'CONTABILIDAD.DESCUENTOS.VER')
                  OR (src.code = 'CONTABILIDAD.CALENDARIO.GENERAR' AND p.code = 'CONTABILIDAD.DESCUENTOS.EDITAR')
WHERE NOT EXISTS (SELECT 1 FROM role_permission x WHERE x.role_id = rp.role_id AND x.permission_id = p.id);

COMMIT;
