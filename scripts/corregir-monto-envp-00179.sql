-- Corrige el monto de ENVP-00179 (OPV-83) en cuentas por cobrar.
--
-- Es solo para la base donde ya se corrió despachar-lf-no-aparecen-y-descargar-reserva.sql en su primera versión,
-- que registró el cargo por la suma de las líneas de la orden (Q 3,665.00). El documento es por Q 3,395.00 en
-- total, con envío (confirmado por el usuario el 2026-12-08): cargo Q 3,365.00 + envío Q 30.00.
--
-- Solo cambia el monto del cargo. El envío histórico, el ajuste de Q 30.00, la fecha y el inventario quedan igual.
-- Si el cargo ya no está en Q 3,665.00 no cambia nada (UPDATE 0). Sin comandos de psql. Termina en ROLLBACK.

BEGIN;

-- Antes: cargo, ajuste de envío y cualquier pago o nota aplicada al documento
SELECT e.id, e.entry_type, e.entry_date, e.amount, e.status, e.invoice_number, e.applied_to_entry_id
FROM customer_account_entry e
JOIN production_order po ON po.id = e.production_order_id
WHERE po.code = 'OPV-83'
ORDER BY e.id;

UPDATE customer_account_entry e
SET amount = 3365.00, updated_at = now()
FROM production_order po
WHERE po.id = e.production_order_id
  AND po.code = 'OPV-83'
  AND e.entry_type = 'CHARGE'
  AND e.status = 'ACTIVE'
  AND e.invoice_number = 'ENVP-00179'
  AND e.amount = 3665.00;
-- Esperado: UPDATE 1

-- Después: cargo Q 3,365.00 + ajuste Q 30.00 = Q 3,395.00
SELECT e.id, e.entry_type, e.entry_date, e.amount, e.status, e.invoice_number, e.applied_to_entry_id
FROM customer_account_entry e
JOIN production_order po ON po.id = e.production_order_id
WHERE po.code = 'OPV-83'
ORDER BY e.id;

SELECT SUM(e.amount) AS total_documento
FROM customer_account_entry e
JOIN production_order po ON po.id = e.production_order_id
WHERE po.code = 'OPV-83' AND e.status = 'ACTIVE' AND e.entry_type IN ('CHARGE', 'CHARGE_ADJUSTMENT');
-- Esperado: 3395.00

ROLLBACK;
