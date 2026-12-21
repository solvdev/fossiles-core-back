-- Venta en línea: guardar cuándo bodega escaneó el QR de la venta en la app.
-- ORDEN DE DESPLIEGUE: correr ANTES de desplegar el back (ddl-auto=validate).
-- Rollback: revertir la app primero y luego
--   ALTER TABLE online_sale DROP COLUMN IF EXISTS warehouse_scanned_at;
-- Se puede correr varias veces.

ALTER TABLE online_sale
    ADD COLUMN IF NOT EXISTS warehouse_scanned_at timestamp;

COMMENT ON COLUMN online_sale.warehouse_scanned_at IS
    'Primer escaneo del QR en bodega (app). NULL = no se ha escaneado. Se limpia al anular el envío.';
