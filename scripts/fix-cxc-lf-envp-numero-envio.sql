-- Cuentas por cobrar LF: el documento debe ser el ENVP del envío que salió, no el apartado en la orden.
--
-- Qué pasaba: desde el 30-oct-2026 cada envío de Luis Felipe toma un ENVP nuevo aunque la OPV ya tuviera uno
-- apartado; el cargo de cartera copiaba el de la orden. El cliente tiene impreso ENVP-00202 y el reporte RUTAS CxC
-- decía ENVP-00171 (OPV-75). Lo mismo en OPV-68, 69, 71, 72, 73, 77, 78, 79, 80, 82, 84, 88 y 89.
--
-- Qué hace (solo órdenes con UN envío ENVP despachado y con número distinto al de la orden):
--   1. Pone el número real en los movimientos de cartera de la orden (cargo, ajuste de envío, abonos, notas).
--   2. Borra el «ENVIO HISTORICO» sobrante: el respaldo de cartera del 08-oct le creó a OPV-68/69/71/72/73 un envío
--      con el número viejo que nunca se envió; el envío real ya llevó toda la orden.
--   3. Pone en la orden el número del envío real.
-- No cambia montos, saldos ni inventario. Deja respaldo en tablas bk_cxc_envp_*.
--
-- Correr junto con el back que trae el arreglo (rama fix/cxc-lf-numero-envio); sin él, el siguiente despacho de
-- una OPV con número apartado vuelve a quedar distinto.
--
-- Termina en ROLLBACK: revisar la salida y cambiar a COMMIT para aplicarlo.
-- Esperado con datos del 07-dic-2026: 14 órdenes, 23 movimientos, 5 envíos históricos y 127 líneas borradas.

BEGIN;

CREATE TEMP TABLE fix_envp ON COMMIT DROP AS
SELECT po.id                     AS po_id,
       po.code,
       upper(btrim(po.vendor_shipment_number)) AS viejo,
       ps.shipment_number        AS nuevo,
       ps.id                     AS shipment_id
FROM production_order po
JOIN product_shipment ps ON ps.production_order_id = po.id
WHERE upper(po.seller_name) LIKE '%LUIS FELIPE%'
  AND po.status <> 'CANCELLED'
  AND upper(btrim(po.vendor_shipment_number)) ~ '^ENVP-[0-9]+$'
  AND ps.shipment_number ~ '^ENVP-[0-9]+$'
  AND ps.status IN ('SENT', 'DELIVERED')
  AND ps.shipment_number <> upper(btrim(po.vendor_shipment_number))
  -- un solo envío ENVP despachado: no hay duda de cuál es el documento
  AND (SELECT count(*) FROM product_shipment x
       WHERE x.production_order_id = po.id
         AND x.status IN ('SENT', 'DELIVERED')
         AND x.shipment_number ~ '^ENVP-[0-9]+$') = 1
  -- el número viejo no está en un envío de verdad (solo puede estar en un histórico sin enviar, o en ninguno)
  AND NOT EXISTS (
        SELECT 1 FROM product_shipment o
        WHERE o.shipment_number = upper(btrim(po.vendor_shipment_number))
          AND NOT (o.production_order_id = po.id
                   AND o.status = 'CONFIRMED'
                   AND o.sent_at IS NULL
                   AND (o.notes ILIKE 'ENVIO HISTORICO%'
                        OR (EXISTS (SELECT 1 FROM product_shipment_detail d WHERE d.shipment_id = o.id)
                            AND NOT EXISTS (SELECT 1 FROM product_shipment_detail d
                                            WHERE d.shipment_id = o.id
                                              AND d.created_at <> TIMESTAMP '2026-10-29 00:00:00')))
                   AND NOT EXISTS (SELECT 1 FROM customer_account_entry e WHERE e.product_shipment_id = o.id)
                   AND NOT EXISTS (SELECT 1 FROM lf_packing_box b WHERE b.shipment_id = o.id)
                   AND NOT EXISTS (SELECT 1 FROM internal_shipment_request r WHERE r.product_shipment_id = o.id))
  );

-- Órdenes a corregir (revisar antes de aplicar)
SELECT f.code, f.viejo AS en_cartera, f.nuevo AS documento_real, po.customer_name,
       (SELECT count(*) FROM customer_account_entry e
        WHERE e.production_order_id = f.po_id AND e.vendor_shipment_number = f.viejo) AS movimientos,
       EXISTS (SELECT 1 FROM product_shipment o WHERE o.shipment_number = f.viejo) AS tiene_historico
FROM fix_envp f
JOIN production_order po ON po.id = f.po_id
ORDER BY f.po_id;

-- Respaldo
CREATE TABLE bk_cxc_envp_entry AS
SELECT now() AS bak_at, e.* FROM customer_account_entry e
JOIN fix_envp f ON f.po_id = e.production_order_id AND e.vendor_shipment_number = f.viejo;

CREATE TABLE bk_cxc_envp_order AS
SELECT now() AS bak_at, po.id, po.code, po.vendor_shipment_number, po.updated_at
FROM production_order po JOIN fix_envp f ON f.po_id = po.id;

CREATE TABLE bk_cxc_envp_shipment AS
SELECT now() AS bak_at, o.* FROM product_shipment o
JOIN fix_envp f ON o.production_order_id = f.po_id AND o.shipment_number = f.viejo;

CREATE TABLE bk_cxc_envp_shipment_detail AS
SELECT now() AS bak_at, d.* FROM product_shipment_detail d
JOIN bk_cxc_envp_shipment o ON o.id = d.shipment_id;

-- 1. Movimientos de cartera con el número real
UPDATE customer_account_entry e
SET vendor_shipment_number = f.nuevo,
    invoice_number = CASE WHEN e.invoice_number = f.viejo THEN f.nuevo ELSE e.invoice_number END,
    description    = replace(e.description, f.viejo, f.nuevo),
    updated_at     = now()
FROM fix_envp f
WHERE e.production_order_id = f.po_id
  AND e.vendor_shipment_number = f.viejo;

-- 2. Histórico sobrante (las guardas ya se validaron al armar fix_envp)
DELETE FROM product_shipment_detail d
USING bk_cxc_envp_shipment o
WHERE d.shipment_id = o.id;

DELETE FROM product_shipment s
USING bk_cxc_envp_shipment o
WHERE s.id = o.id
  AND s.status = 'CONFIRMED'
  AND s.sent_at IS NULL;

-- 3. La orden muestra el número de su envío
UPDATE production_order po
SET vendor_shipment_number = f.nuevo,
    updated_at = now()
FROM fix_envp f
WHERE po.id = f.po_id;

-- Después: debe salir vacío (ningún movimiento activo de estas órdenes con otro número)
SELECT e.id, e.entry_type, e.vendor_shipment_number, e.invoice_number, f.code, f.nuevo
FROM customer_account_entry e
JOIN fix_envp f ON f.po_id = e.production_order_id
WHERE e.status = 'ACTIVE'
  AND (e.vendor_shipment_number IS DISTINCT FROM f.nuevo
       OR (e.entry_type IN ('CHARGE', 'CHARGE_ADJUSTMENT') AND e.invoice_number IS DISTINCT FROM f.nuevo));

-- Después: debe salir vacío (LF con un solo envío ENVP despachado y número distinto en la orden)
SELECT po.code, po.vendor_shipment_number, ps.shipment_number
FROM production_order po
JOIN product_shipment ps ON ps.production_order_id = po.id
WHERE upper(po.seller_name) LIKE '%LUIS FELIPE%'
  AND po.status <> 'CANCELLED'
  AND ps.shipment_number ~ '^ENVP-[0-9]+$'
  AND ps.status IN ('SENT', 'DELIVERED')
  AND ps.shipment_number <> po.vendor_shipment_number
  AND (SELECT count(*) FROM product_shipment x
       WHERE x.production_order_id = po.id AND x.status IN ('SENT', 'DELIVERED')
         AND x.shipment_number ~ '^ENVP-[0-9]+$') = 1;

ROLLBACK;
