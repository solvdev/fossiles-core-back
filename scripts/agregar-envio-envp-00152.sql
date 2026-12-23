-- ENVP-00152 (OPV-66): le faltan los Q 30.00 de envío en cuentas por cobrar.
--
-- El cargo de esta orden es el de la carga inicial del 08-oct y solo trae productos (Q 9,974.00). La orden sí
-- tiene Q 30.00 de costo de envío, pero su envío histórico no lo traía y nunca tuvo ajuste de envío. Los otros
-- documentos históricos despachados no tienen este hueco: ENVP-00147 ya lo trae dentro del cargo, ENVP-00158 lo
-- trae en su envío y ENVP-00148 no lleva envío.
--
-- Qué hace: pone Q 30.00 de costo de envío en el envío histórico y crea el ajuste de envío aplicado al cargo,
-- igual que lo hace la app al despachar. El documento queda en Q 10,004.00.
-- Solo aplica si el envío ya está despachado y no tiene ajuste; si no, no cambia nada.
-- Sin comandos de psql. Termina en ROLLBACK.

BEGIN;

-- Antes
SELECT e.id, e.entry_type, e.entry_date, e.amount, e.status, e.invoice_number, e.product_shipment_id, e.applied_to_entry_id
FROM customer_account_entry e
JOIN production_order po ON po.id = e.production_order_id
WHERE po.code = 'OPV-66'
ORDER BY e.id;

SELECT s.id, s.shipment_number, s.status, s.sent_at, s.shipping_cost
FROM product_shipment s
JOIN production_order po ON po.id = s.production_order_id
WHERE po.code = 'OPV-66';

-- Envío histórico despachado de la orden, sin ajuste de envío
CREATE TEMP TABLE envio_152 ON COMMIT DROP AS
SELECT s.id AS shipment_id, c.id AS charge_id
FROM production_order po
JOIN product_shipment s ON s.production_order_id = po.id AND s.status IN ('SENT', 'DELIVERED')
JOIN customer_account_entry c ON c.production_order_id = po.id
     AND c.entry_type = 'CHARGE' AND c.status = 'ACTIVE' AND c.product_shipment_id IS NULL
WHERE po.code = 'OPV-66'
  AND po.vendor_shipment_number = 'ENVP-00152'
  AND COALESCE(s.shipping_cost, 0) = 0
  AND (SELECT COUNT(*) FROM product_shipment x
       WHERE x.production_order_id = po.id AND x.status IN ('SENT', 'DELIVERED')) = 1
  AND NOT EXISTS (SELECT 1 FROM customer_account_entry a
                  WHERE a.production_order_id = po.id AND a.entry_type = 'CHARGE_ADJUSTMENT' AND a.status <> 'VOID');

UPDATE product_shipment s
SET shipping_cost = 30.00, updated_at = now()
FROM envio_152 t
WHERE s.id = t.shipment_id;
-- Esperado: UPDATE 1

INSERT INTO customer_account_entry (customer_id, entry_type, entry_date, amount, applied_to_entry_id,
                                    production_order_id, product_shipment_id, vendor_shipment_number,
                                    order_kind, status, invoice_number, document_number, created_at, updated_at)
SELECT c.customer_id, 'CHARGE_ADJUSTMENT', c.entry_date, 30.00, c.id,
       c.production_order_id, t.shipment_id, c.vendor_shipment_number,
       c.order_kind, 'ACTIVE', c.invoice_number, c.document_number, now(), now()
FROM envio_152 t
JOIN customer_account_entry c ON c.id = t.charge_id;
-- Esperado: INSERT 0 1

-- Después: cargo Q 9,974.00 + ajuste de envío Q 30.00 = Q 10,004.00
SELECT e.id, e.entry_type, e.entry_date, e.amount, e.status, e.invoice_number, e.product_shipment_id, e.applied_to_entry_id
FROM customer_account_entry e
JOIN production_order po ON po.id = e.production_order_id
WHERE po.code = 'OPV-66'
ORDER BY e.id;

SELECT SUM(e.amount) AS total_documento
FROM customer_account_entry e
JOIN production_order po ON po.id = e.production_order_id
WHERE po.code = 'OPV-66' AND e.status = 'ACTIVE' AND e.entry_type IN ('CHARGE', 'CHARGE_ADJUSTMENT');
-- Esperado: 10004.00

ROLLBACK;
