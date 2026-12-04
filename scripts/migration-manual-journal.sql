-- Partidas contables manuales y catálogo de cuentas.
-- Ejecutar ANTES de desplegar el back (ddl-auto=validate). Es idempotente.
-- Las líneas de cada partida se guardan en accounting_entry con document_type 'MANUAL_ENTRY' (y 'MANUAL_ENTRY_VOID'
-- para la reversa al anular), así aparecen en Asientos Contables junto a las automáticas.

-- Catálogo de cuentas contables: lo mantiene Contabilidad.
CREATE TABLE IF NOT EXISTS ledger_account (
    id         BIGSERIAL PRIMARY KEY,
    code       VARCHAR(50)  NOT NULL,
    name       VARCHAR(200) NOT NULL,
    active     BOOLEAN      NOT NULL DEFAULT TRUE,
    created_by BIGINT,
    created_at TIMESTAMP    NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_ledger_account_code ON ledger_account (code);

-- Encabezado de la partida. number = 'PD-00001' (se pone al guardar, con el id).
-- status: ACTIVO | ANULADO
CREATE TABLE IF NOT EXISTS manual_journal_entry (
    id          BIGSERIAL PRIMARY KEY,
    number      VARCHAR(20),
    entry_date  DATE          NOT NULL,
    description VARCHAR(500)  NOT NULL,
    reference   VARCHAR(100),
    total       NUMERIC(15,2) NOT NULL,
    status      VARCHAR(10)   NOT NULL DEFAULT 'ACTIVO',
    void_reason VARCHAR(300),
    voided_at   TIMESTAMP,
    voided_by   BIGINT,
    created_by  BIGINT,
    created_at  TIMESTAMP     NOT NULL DEFAULT NOW(),
    CONSTRAINT chk_manual_journal_total CHECK (total > 0),
    CONSTRAINT chk_manual_journal_status CHECK (status IN ('ACTIVO', 'ANULADO'))
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_manual_journal_number ON manual_journal_entry (number);
CREATE INDEX IF NOT EXISTS idx_manual_journal_date ON manual_journal_entry (entry_date);
CREATE INDEX IF NOT EXISTS idx_accounting_entry_document ON accounting_entry (document_type, document_id);

-- Siembra del catálogo: primero las cuentas que usa el sistema (con el código que tengan configurado), luego las
-- cuentas de bancos y por último cualquier código que ya tenga asientos. Lo que ya existe no se toca.
INSERT INTO ledger_account (code, name)
SELECT COALESCE(sc.config_value, d.code), d.name
FROM (VALUES
    ('accounting.inventory.account',                       '1.1.3.01', 'Inventario de Materiales'),
    ('accounting.purchases_in_transit.account',            '1.1.3.02', 'Compras en Tránsito'),
    ('accounting.accounts_payable.account',                '2.1.1.01', 'Cuentas por Pagar'),
    ('accounting.material_cost.account',                   '5.1.1.01', 'Costo de Materiales'),
    ('accounting.inventory_variance.account',              '5.1.1.02', 'Variación de Inventario'),
    ('accounting.payroll.salaries_plant.account',          '5.1.2.01', 'Mano de obra directa'),
    ('accounting.payroll.salaries_admin.account',          '6.1.1.01', 'Sueldos de administración'),
    ('accounting.payroll.bonification.account',            '6.1.1.02', 'Bonificación incentivo'),
    ('accounting.payroll.employer_contributions.account',  '6.1.1.03', 'Cuota patronal IGSS, IRTRA e INTECAP'),
    ('accounting.payroll.igss_payable.account',            '2.1.3.01', 'IGSS por pagar'),
    ('accounting.payroll.isr_payable.account',             '2.1.3.02', 'ISR retenido por pagar'),
    ('accounting.payroll.other_deductions.account',        '2.1.3.03', 'Otras deducciones por pagar'),
    ('accounting.payroll.employee_receivable.account',     '1.1.2.05', 'Cuentas por cobrar a colaboradores'),
    ('accounting.payroll.employee_sales.account',          '4.1.1.03', 'Ventas a colaboradores'),
    ('accounting.payroll.employee_recovery.account',       '4.2.1.03', 'Recuperación de faltantes y daños a cargo de colaboradores'),
    ('accounting.payroll.bank.account',                    '1.1.1.02', 'Bancos'),
    ('accounting.payroll.cash.account',                    '1.1.1.01', 'Caja')
) AS d(config_key, code, name)
LEFT JOIN system_config sc ON sc.config_key = d.config_key AND NULLIF(TRIM(sc.config_value), '') IS NOT NULL
ON CONFLICT (code) DO NOTHING;

INSERT INTO ledger_account (code, name)
SELECT DISTINCT ON (TRIM(ledger_code)) TRIM(ledger_code), COALESCE(NULLIF(TRIM(ledger_name), ''), name)
FROM bank_account
WHERE NULLIF(TRIM(ledger_code), '') IS NOT NULL
ORDER BY TRIM(ledger_code), id
ON CONFLICT (code) DO NOTHING;

INSERT INTO ledger_account (code, name)
SELECT code, name
FROM (
    SELECT TRIM(account_code) AS code,
           COALESCE(NULLIF(TRIM(account_name), ''), 'Cuenta ' || TRIM(account_code)) AS name,
           ROW_NUMBER() OVER (PARTITION BY TRIM(account_code) ORDER BY COUNT(*) DESC) AS rn
    FROM accounting_entry
    WHERE NULLIF(TRIM(account_code), '') IS NOT NULL
    GROUP BY TRIM(account_code), COALESCE(NULLIF(TRIM(account_name), ''), 'Cuenta ' || TRIM(account_code))
) t
WHERE rn = 1
ON CONFLICT (code) DO NOTHING;

-- Permisos. Se asignan a los roles que ya pagan a proveedores; ADMIN siempre puede. Cerrar sesión y volver a entrar.
INSERT INTO permission (code, description, module, action)
SELECT 'CONTABILIDAD.PARTIDAS.VER', 'Ver partidas contables manuales y el catálogo de cuentas', 'CONTABILIDAD', 'VER'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code = 'CONTABILIDAD.PARTIDAS.VER');

INSERT INTO permission (code, description, module, action)
SELECT 'CONTABILIDAD.PARTIDAS.CREAR', 'Registrar partidas contables manuales y mantener el catálogo de cuentas', 'CONTABILIDAD', 'CREAR'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code = 'CONTABILIDAD.PARTIDAS.CREAR');

INSERT INTO permission (code, description, module, action)
SELECT 'CONTABILIDAD.PARTIDAS.ANULAR', 'Anular partidas contables manuales', 'CONTABILIDAD', 'ANULAR'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code = 'CONTABILIDAD.PARTIDAS.ANULAR');

INSERT INTO role_permission (role_id, permission_id)
SELECT DISTINCT rp.role_id, p.id
FROM role_permission rp
JOIN permission pay ON pay.id = rp.permission_id AND pay.code = 'CONTABILIDAD.PAGOS_PROVEEDORES.PAGAR'
JOIN permission p ON p.code IN ('CONTABILIDAD.PARTIDAS.VER', 'CONTABILIDAD.PARTIDAS.CREAR', 'CONTABILIDAD.PARTIDAS.ANULAR')
WHERE NOT EXISTS (SELECT 1 FROM role_permission x WHERE x.role_id = rp.role_id AND x.permission_id = p.id);
