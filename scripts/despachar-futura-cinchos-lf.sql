-- Cartera de Luis Felipe, GRUPO COMERCIAL FUTURA (cinchos): documentos ya entregados que no salen en cartera.
-- Lista dada por el usuario el 2026-12-08 (números del documento impreso).
--
-- Causa: un envío de cinchos de Luis Felipe no tenía forma de marcarse como enviado (en «Preparar envíos» el
-- botón «Enviar» estaba bloqueado para Luis Felipe y el despacho móvil excluye cinchos). El cargo de cuentas por
-- cobrar nace al despachar, así que desde el 30-oct ningún envío de cinchos generó cargo.
--
-- PARTE 1. 44 envíos OPC-n-ENV-000nn en CONFIRMED (los de la lista) -> SENT con la fecha de su documento, más
--   su cargo por despacho (cantidad x precio congelado en cada línea del envío, igual que lo calcula la app) y
--   el ajuste por su costo de envío. El cargo lleva el número impreso (OPC-n-ENV-000nn).
-- PARTE 2. ENVP-00154 (OPC-125) y ENVP-00155 (OPC-126): ya tienen cargo por orden completa; solo se marca el
--   envío como despachado y la cartera muestra el cargo recortado a lo que lleva el envío, más su envío.
--   ENVP-00165 (OPC-128): envío -> SENT, cargo y ajuste de envío.
-- PARTE 3. ENVP-00183 (OPV-85, marcas): no tenía envío ni cargo. Según la nota de la orden salió junto con el
--   despacho de cinchos OPC-137 (24-nov). Se crea su envío histórico SENT, el cargo por las líneas de la orden
--   (Q 476.00) y Q 30.00 de envío (el costo de envío guardado en la orden). Revisar el envío antes de aplicar.
--
-- No mueve inventario: estas órdenes no tienen piezas en la reserva ni en bodega.
-- No incluye (no estaban en la lista): OPC-148-ENV-00010, OPC-147-ENV-00021, OPC-144-ENV-00023 ni los
-- generados el 07-dic (00052 a 00056); esos se despachan con «Enviar» cuando salgan.
-- ENVP-00100 (OPV-47) está pagado completo y ENVP-00161 (OPC-119) ya tiene cargo visible: no se tocan.
--
-- Sin comandos de psql (corre en DataGrip). Respaldo en bk_futura_20261208_*. Termina en ROLLBACK.

BEGIN;

-- Números de la lista (correlativo del documento OPC-n-ENV-000nn)
CREATE TEMP TABLE futura_lista ON COMMIT DROP AS
SELECT unnest(ARRAY[2,4,5,7,8,9,11,12,13,14,15,16,17,18,19,20,24,25,26,27,28,29,30,31,32,33,34,35,36,37,38,39,
                    40,41,42,43,44,45,46,47,48,49,50,51]) AS seq;

-- Envíos a despachar con cargo nuevo: los 44 de la lista y ENVP-00165
CREATE TEMP TABLE futura_envio ON COMMIT DROP AS
SELECT s.id AS shipment_id, s.shipment_number, s.partial_release_id, s.shipping_cost,
       po.id AS po_id, po.code AS po_code, po.customer_id, po.vendor_shipment_number AS envp_orden,
       COALESCE(substring(s.notes FROM 'DOCUMENT_DATE:([0-9]{4}-[0-9]{2}-[0-9]{2})')::date,
                s.created_at::date) AS fecha,
       -- número con el que se cobra: el impreso en el documento
       CASE WHEN s.shipment_number ~ '^OPC-[0-9]+-ENV-[0-9]+$' THEN s.shipment_number
            ELSE po.vendor_shipment_number END AS documento,
       (SELECT ROUND(SUM(ROUND(d.quantity) * d.unit_price), 2)
          FROM product_shipment_detail d WHERE d.shipment_id = s.id AND ROUND(d.quantity) > 0) AS productos
FROM product_shipment s
JOIN production_order po ON po.id = s.production_order_id
WHERE s.status = 'CONFIRMED'
  AND s.sent_at IS NULL
  AND s.location_id IS NULL
  AND UPPER(COALESCE(po.seller_name, '')) LIKE '%LUIS FELIPE%'
  AND po.order_type LIKE 'CINCHOS%'
  AND po.status <> 'CANCELLED'
  AND po.customer_id IS NOT NULL
  AND (
        (s.shipment_number ~ '^OPC-[0-9]+-ENV-[0-9]+$'
         AND substring(s.shipment_number FROM 'ENV-([0-9]+)$')::int IN (SELECT seq FROM futura_lista))
        OR (po.code = 'OPC-128' AND s.shipment_number = 'ENVP-00165-ENV-00001')
  )
  -- sin cargo propio y sin cargo por orden completa (esas van en la parte 2)
  AND NOT EXISTS (SELECT 1 FROM customer_account_entry e
                  WHERE e.entry_type = 'CHARGE' AND e.status <> 'VOID'
                    AND (e.product_shipment_id = s.id
                         OR (e.production_order_id = po.id AND e.product_shipment_id IS NULL)))
  -- todas las líneas con precio
  AND NOT EXISTS (SELECT 1 FROM product_shipment_detail d
                  WHERE d.shipment_id = s.id AND ROUND(d.quantity) > 0 AND COALESCE(d.unit_price, 0) <= 0);

-- 0. Lo que se va a registrar (esperado: 45 envíos)
SELECT shipment_number, po_code, envp_orden, fecha, productos, shipping_cost AS envio, documento
FROM futura_envio ORDER BY shipment_number;
SELECT COUNT(*) AS envios, SUM(productos) AS productos, SUM(COALESCE(shipping_cost, 0)) AS envio FROM futura_envio;

-- Números de la lista que no entraron (esperado: 0 filas)
SELECT l.seq AS numero_sin_envio
FROM futura_lista l
WHERE NOT EXISTS (SELECT 1 FROM futura_envio f
                  WHERE f.shipment_number ~ ('-ENV-0*' || l.seq || '$'));

-- 1. Respaldo
DROP TABLE IF EXISTS bk_futura_20261208_shipment;
CREATE TABLE bk_futura_20261208_shipment AS
SELECT s.* FROM product_shipment s
WHERE s.id IN (SELECT shipment_id FROM futura_envio)
   OR s.shipment_number IN ('ENVP-00154-ENV-00001', 'ENVP-00155-ENV-00001');

-- 2. PARTE 1 (y ENVP-00165): envío -> SENT con la fecha del documento
UPDATE product_shipment s
SET status = 'SENT', sent_at = f.fecha + time '12:00', updated_at = now()
FROM futura_envio f
WHERE s.id = f.shipment_id AND s.status = 'CONFIRMED';
-- Esperado: UPDATE 45

-- Cargo por despacho
INSERT INTO customer_account_entry (customer_id, entry_type, entry_date, amount, description,
                                    production_order_id, partial_release_id, product_shipment_id,
                                    vendor_shipment_number, order_kind, status, invoice_number, document_number,
                                    created_at, updated_at)
SELECT f.customer_id, 'CHARGE', f.fecha, f.productos, 'Despacho ' || f.shipment_number,
       f.po_id, f.partial_release_id, f.shipment_id,
       f.documento, 'OPC', 'ACTIVE', f.documento, f.po_code, now(), now()
FROM futura_envio f
WHERE f.productos > 0
ORDER BY f.shipment_id;
-- Esperado: INSERT 0 45

-- Ajuste por costo de envío
INSERT INTO customer_account_entry (customer_id, entry_type, entry_date, amount, applied_to_entry_id,
                                    production_order_id, partial_release_id, product_shipment_id,
                                    vendor_shipment_number, order_kind, status, invoice_number, document_number,
                                    created_at, updated_at)
SELECT c.customer_id, 'CHARGE_ADJUSTMENT', c.entry_date, ROUND(f.shipping_cost, 2), c.id,
       c.production_order_id, c.partial_release_id, c.product_shipment_id,
       c.vendor_shipment_number, c.order_kind, 'ACTIVE', c.invoice_number, c.document_number, now(), now()
FROM futura_envio f
JOIN customer_account_entry c ON c.product_shipment_id = f.shipment_id
     AND c.entry_type = 'CHARGE' AND c.status = 'ACTIVE'
WHERE f.shipping_cost > 0
  AND NOT EXISTS (SELECT 1 FROM customer_account_entry a
                  WHERE a.entry_type = 'CHARGE_ADJUSTMENT' AND a.status <> 'VOID'
                    AND a.product_shipment_id = f.shipment_id)
ORDER BY f.shipment_id;
-- Esperado: INSERT 0 41 (4 envíos no llevan costo de envío)

-- 3. PARTE 2: ENVP-00154 y ENVP-00155 (ya tienen cargo por orden completa)
UPDATE product_shipment s
SET status = 'SENT',
    sent_at = COALESCE(substring(s.notes FROM 'DOCUMENT_DATE:([0-9]{4}-[0-9]{2}-[0-9]{2})')::date,
                       s.created_at::date) + time '12:00',
    updated_at = now()
FROM production_order po
WHERE po.id = s.production_order_id
  AND (po.code, s.shipment_number) IN (('OPC-125', 'ENVP-00154-ENV-00001'), ('OPC-126', 'ENVP-00155-ENV-00001'))
  AND s.status = 'CONFIRMED'
  AND s.sent_at IS NULL
  AND EXISTS (SELECT 1 FROM customer_account_entry e
              WHERE e.production_order_id = po.id AND e.entry_type = 'CHARGE' AND e.status = 'ACTIVE'
                AND e.product_shipment_id IS NULL);
-- Esperado: UPDATE 2

-- 4. PARTE 3: OPV-85 / ENVP-00183 (envío histórico SENT + cargo + ajuste de envío)
INSERT INTO product_shipment (production_order_id, shipment_number, status, notes, shipping_cost,
                              without_distribution, created_at, sent_at, updated_at)
SELECT po.id, 'ENVP-00183', 'SENT',
       'ENVIO HISTORICO: la mercaderia salio con el despacho de cinchos OPC-137 (documento ENVP-00183); se registra para cuentas por cobrar.',
       30.00, false, DATE '2026-11-24' + time '12:00', DATE '2026-11-24' + time '12:00', now()
FROM production_order po
WHERE po.code = 'OPV-85'
  AND po.vendor_shipment_number = 'ENVP-00183'
  AND po.status <> 'CANCELLED'
  AND NOT EXISTS (SELECT 1 FROM product_shipment s WHERE s.production_order_id = po.id)
  AND NOT EXISTS (SELECT 1 FROM product_shipment s WHERE s.shipment_number = 'ENVP-00183')
  AND NOT EXISTS (SELECT 1 FROM customer_account_entry e
                  WHERE e.production_order_id = po.id AND e.entry_type = 'CHARGE' AND e.status = 'ACTIVE');
-- Esperado: INSERT 0 1

INSERT INTO customer_account_entry (customer_id, entry_type, entry_date, amount, description,
                                    production_order_id, product_shipment_id, vendor_shipment_number,
                                    order_kind, status, invoice_number, document_number, created_at, updated_at)
SELECT po.customer_id, 'CHARGE', s.sent_at::date,
       (SELECT ROUND(SUM(i.quantity * i.unit_price), 2) FROM production_order_item i WHERE i.production_order_id = po.id),
       'Despacho ENVP-00183', po.id, s.id, 'ENVP-00183', 'OPC', 'ACTIVE', 'ENVP-00183', po.code, now(), now()
FROM production_order po
JOIN product_shipment s ON s.production_order_id = po.id AND s.shipment_number = 'ENVP-00183' AND s.status = 'SENT'
WHERE po.code = 'OPV-85'
  AND po.customer_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM customer_account_entry e
                  WHERE e.production_order_id = po.id AND e.entry_type = 'CHARGE' AND e.status = 'ACTIVE')
  AND NOT EXISTS (SELECT 1 FROM production_order_item i
                  WHERE i.production_order_id = po.id AND COALESCE(i.quantity, 0) > 0
                    AND COALESCE(i.unit_price, 0) <= 0);
-- Esperado: INSERT 0 1 (Q 476.00)

INSERT INTO customer_account_entry (customer_id, entry_type, entry_date, amount, applied_to_entry_id,
                                    production_order_id, product_shipment_id, vendor_shipment_number,
                                    order_kind, status, invoice_number, document_number, created_at, updated_at)
SELECT c.customer_id, 'CHARGE_ADJUSTMENT', c.entry_date, s.shipping_cost, c.id,
       c.production_order_id, c.product_shipment_id, c.vendor_shipment_number,
       c.order_kind, 'ACTIVE', c.invoice_number, c.document_number, now(), now()
FROM customer_account_entry c
JOIN product_shipment s ON s.id = c.product_shipment_id
WHERE c.entry_type = 'CHARGE' AND c.status = 'ACTIVE'
  AND s.shipment_number = 'ENVP-00183'
  AND s.shipping_cost > 0
  AND NOT EXISTS (SELECT 1 FROM customer_account_entry a
                  WHERE a.entry_type = 'CHARGE_ADJUSTMENT' AND a.status <> 'VOID'
                    AND a.product_shipment_id = c.product_shipment_id);
-- Esperado: INSERT 0 1 (Q 30.00)

-- 5. Verificación
-- 5a. Cargos nuevos por cliente
SELECT cu.name AS cliente, COUNT(*) FILTER (WHERE e.entry_type = 'CHARGE') AS documentos,
       SUM(e.amount) AS total
FROM customer_account_entry e
JOIN customer cu ON cu.id = e.customer_id
WHERE e.created_at >= now() - interval '5 minutes'
  AND e.entry_type IN ('CHARGE', 'CHARGE_ADJUSTMENT')
GROUP BY cu.name ORDER BY cu.name;

SELECT COUNT(*) FILTER (WHERE e.entry_type = 'CHARGE') AS cargos,
       COUNT(*) FILTER (WHERE e.entry_type = 'CHARGE_ADJUSTMENT') AS ajustes_envio,
       SUM(e.amount) AS total
FROM customer_account_entry e
WHERE e.created_at >= now() - interval '5 minutes' AND e.entry_type IN ('CHARGE', 'CHARGE_ADJUSTMENT');

-- 5b. Todo cargo nuevo está ligado a un envío SENT y a su orden (0 filas)
SELECT e.id, e.invoice_number
FROM customer_account_entry e
LEFT JOIN product_shipment s ON s.id = e.product_shipment_id
WHERE e.created_at >= now() - interval '5 minutes'
  AND e.entry_type IN ('CHARGE', 'CHARGE_ADJUSTMENT')
  AND (s.id IS NULL OR s.status <> 'SENT' OR s.production_order_id IS DISTINCT FROM e.production_order_id);

-- 5c. Envíos de cinchos de Luis Felipe que siguen sin despachar (para revisar aparte)
SELECT s.shipment_number, po.code, s.created_at::date AS creado, LEFT(po.customer_name, 40) AS cliente
FROM product_shipment s
JOIN production_order po ON po.id = s.production_order_id
WHERE s.status = 'CONFIRMED'
  AND UPPER(COALESCE(po.seller_name, '')) LIKE '%LUIS FELIPE%'
  AND po.order_type LIKE 'CINCHOS%'
ORDER BY s.id;

ROLLBACK;
