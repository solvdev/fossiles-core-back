-- Contabilidad: el contador puede ver y editar proveedores desde su menú.
-- Correr ANTES de desplegar el front. Se asigna a los roles que ya pueden registrar pagos a proveedores.
-- Después, cerrar sesión y volver a entrar.

INSERT INTO permission (code, description, module, action)
SELECT 'CONTABILIDAD.PROVEEDORES.VER', 'Ver proveedores desde Contabilidad', 'CONTABILIDAD', 'VER'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code = 'CONTABILIDAD.PROVEEDORES.VER');

INSERT INTO permission (code, description, module, action)
SELECT 'CONTABILIDAD.PROVEEDORES.EDITAR', 'Crear y editar proveedores (código, NIT, días de crédito, nombre del cheque) desde Contabilidad', 'CONTABILIDAD', 'EDITAR'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code = 'CONTABILIDAD.PROVEEDORES.EDITAR');

INSERT INTO role_permission (role_id, permission_id)
SELECT DISTINCT rp.role_id, p.id
FROM role_permission rp
JOIN permission pay ON pay.id = rp.permission_id AND pay.code = 'CONTABILIDAD.PAGOS_PROVEEDORES.PAGAR'
JOIN permission p ON p.code IN ('CONTABILIDAD.PROVEEDORES.VER', 'CONTABILIDAD.PROVEEDORES.EDITAR')
WHERE NOT EXISTS (SELECT 1 FROM role_permission x WHERE x.role_id = rp.role_id AND x.permission_id = p.id);
