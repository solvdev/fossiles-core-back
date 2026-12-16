-- Ejecutar después de migration-payroll.sql y antes del backend.
BEGIN;
SET LOCAL lock_timeout = '5s';

ALTER TABLE employee DROP CONSTRAINT IF EXISTS chk_employee_pay_group;
ALTER TABLE employee ADD CONSTRAINT chk_employee_pay_group CHECK (pay_group IN ('PLANTA', 'ADMINISTRACION', 'KIOSCOS'));
ALTER TABLE payroll_run DROP CONSTRAINT IF EXISTS payroll_run_pay_group_check;
ALTER TABLE payroll_run ADD CONSTRAINT payroll_run_pay_group_check CHECK (pay_group IN ('PLANTA', 'ADMINISTRACION', 'KIOSCOS'));

-- Registrar el corte una sola vez. El histórico conserva fechas, estados e importes.
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_attribute WHERE attrelid = 'payroll_run'::regclass
                   AND attname = 'includes_kiosks' AND NOT attisdropped) THEN
        ALTER TABLE payroll_run ADD COLUMN includes_kiosks BOOLEAN NOT NULL DEFAULT FALSE;
        ALTER TABLE payroll_run_line ADD COLUMN pay_section VARCHAR(20)
            CHECK (pay_section IN ('PLANTA', 'ADMINISTRACION', 'KIOSCOS'));
        UPDATE payroll_run SET includes_kiosks = TRUE WHERE pay_group = 'ADMINISTRACION';

        -- Sin departamento conocido en una corrida compartida, la línea queda en la vista completa.
        UPDATE payroll_run_line l SET pay_section = CASE
            WHEN r.pay_group <> 'ADMINISTRACION' THEN r.pay_group
            WHEN d.id IS NULL THEN NULL
            WHEN upper(concat_ws(' ', d.name, d.code)) ~ 'KIOS(CO|K)' THEN 'KIOSCOS'
            ELSE 'ADMINISTRACION' END
        FROM payroll_run r, (SELECT line.id AS line_id, dep.id, dep.name, dep.code
                             FROM payroll_run_line line LEFT JOIN department dep ON dep.id = line.department_id) d
        WHERE l.run_id = r.id AND l.id = d.line_id;

        UPDATE employee e SET pay_group = 'KIOSCOS'
        FROM department d WHERE d.id = e.department_id AND e.pay_group = 'ADMINISTRACION'
            AND upper(concat_ws(' ', d.name, d.code)) ~ 'KIOS(CO|K)';
    END IF;
END $$;

-- Carga inicial. Reejecutar la migración conserva las asignaciones y las revocaciones posteriores.
DO $$
BEGIN
    IF to_regclass('payroll_user_section') IS NULL THEN
        CREATE TABLE payroll_user_section (
            id BIGSERIAL PRIMARY KEY,
            user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
            pay_group VARCHAR(20) NOT NULL CHECK (pay_group IN ('PLANTA', 'ADMINISTRACION', 'KIOSCOS')),
            UNIQUE (user_id, pay_group)
        );

        INSERT INTO payroll_user_section (user_id, pay_group)
        SELECT u.id, asignacion.pay_group
        FROM (VALUES ('mdelapaz', 'KIOSCOS'), ('rob.lique', 'ADMINISTRACION'), ('gminas', 'PLANTA'))
            AS asignacion(username, pay_group)
        JOIN users u ON u.username = asignacion.username;
    END IF;
END $$;

COMMIT;

-- Acceso a las tres secciones: sustituir el parámetro de psql por la cuenta autorizada
-- y ejecutar esta sentencia por separado tras confirmar su identidad.
-- INSERT INTO payroll_user_section (user_id, pay_group)
-- SELECT u.id, s.pay_group FROM users u
-- CROSS JOIN (VALUES ('PLANTA'), ('ADMINISTRACION'), ('KIOSCOS')) AS s(pay_group)
-- WHERE u.username = :'usuario_administrador' AND lower(u.status) = 'active'
-- ON CONFLICT (user_id, pay_group) DO NOTHING;
