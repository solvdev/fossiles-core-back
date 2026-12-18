-- Rentas de fecha variable: el día de pago 0 significa «no tiene día fijo, vence según la factura del arrendador».
-- No hace falta correrlo antes del back (no cambia columnas), pero SIN este script no se puede guardar
-- una renta como «fecha variable»: la base rechaza el día 0. Es idempotente.

BEGIN;

ALTER TABLE kiosk_rent DROP CONSTRAINT IF EXISTS chk_kiosk_rent_day;
ALTER TABLE kiosk_rent ADD CONSTRAINT chk_kiosk_rent_day
    CHECK (payment_day IS NULL OR payment_day BETWEEN 0 AND 31);

ALTER TABLE other_rent DROP CONSTRAINT IF EXISTS chk_other_rent_day;
ALTER TABLE other_rent ADD CONSTRAINT chk_other_rent_day
    CHECK (payment_day IS NULL OR payment_day BETWEEN 0 AND 31);

COMMIT;
