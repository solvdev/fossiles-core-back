-- Proveedor a crédito o de contado.
-- Ejecutar ANTES de desplegar el back (ddl-auto=validate). Es idempotente: se puede correr más de una vez.
--
-- Todos los proveedores quedan «a crédito», que es como se venían manejando en cuentas por pagar.
-- Los de contado se marcan después desde Proveedores o desde Cuentas por pagar.

BEGIN;

ALTER TABLE supplier ADD COLUMN IF NOT EXISTS is_credit BOOLEAN NOT NULL DEFAULT TRUE;

COMMIT;
