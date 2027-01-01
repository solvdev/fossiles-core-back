-- Cuentas por cobrar: permitir el ajuste de envío de una venta directa de Luis Felipe (envío sin OPV/OPC).
--
-- La restricción chk_customer_account_entry_adjustment_links exigía que todo ajuste de envío tuviera orden de
-- producción, envío y cargo. Una venta directa no tiene orden, así que al enviar un envío directo con costo de
-- envío la base rechazaba el ajuste y todo el despacho se deshacía con «Ocurrió un error interno» (caso
-- ENVP-00230, 2026-12-08).
--
-- Desde ahora el ajuste de envío exige el envío y el cargo al que aplica; la orden es opcional.
-- No cambia ningún dato. Se puede correr con el back arriba. Sin comandos de psql. Termina en ROLLBACK.

BEGIN;
SET LOCAL lock_timeout = '5s';

ALTER TABLE customer_account_entry DROP CONSTRAINT IF EXISTS chk_customer_account_entry_adjustment_links;
ALTER TABLE customer_account_entry
    ADD CONSTRAINT chk_customer_account_entry_adjustment_links CHECK (
        entry_type <> 'CHARGE_ADJUSTMENT'
        OR status = 'VOID'
        OR (product_shipment_id IS NOT NULL
            AND applied_to_entry_id IS NOT NULL)
    );

-- Verificación: la restricción quedó sin exigir la orden (no debe aparecer production_order_id)
SELECT conname, pg_get_constraintdef(oid) AS definicion
FROM pg_constraint
WHERE conrelid = 'customer_account_entry'::regclass
  AND conname = 'chk_customer_account_entry_adjustment_links';

ROLLBACK;
