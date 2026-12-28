-- Anulación de boletas de cambio (solo administradores).
-- Correr ANTES de desplegar el back: la entidad valida estas columnas.
-- Idempotente.

ALTER TABLE kiosk_exchange_slip ADD COLUMN IF NOT EXISTS voided_at   timestamp without time zone;
ALTER TABLE kiosk_exchange_slip ADD COLUMN IF NOT EXISTS voided_by   bigint;
ALTER TABLE kiosk_exchange_slip ADD COLUMN IF NOT EXISTS void_reason varchar(1000);
