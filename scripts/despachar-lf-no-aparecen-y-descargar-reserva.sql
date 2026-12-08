-- Cartera de Luis Felipe: documentos que ya salieron y no aparecen en el reporte RUTAS CxC, y piezas ya
-- despachadas que siguen contando en la reserva de Luis Felipe (RESERVA_LF).
-- Confirmado con el usuario (2026-12-08): todo lo que no aparece ya fue despachado y debe marcarse; si había
-- stock de eso en la reserva de Luis Felipe hay que descargarlo sin tocar lo de otras órdenes.
--
-- PARTE 1. Envíos históricos sin enviar -> SENT (sent_at = created_at, como los históricos ya enviados):
--     OPV-63 ENVP-00147 (Q 8,352.00, ya pagado)      OPK-34 ENVP-00148 (Q 1,970.00)
--     OPV-66 ENVP-00152 (Q 9,974.00)                 OPV-70 ENVP-00158 (Q 4,056.00 + Q 30.00 de envío)
--   CxC recorta el cargo por orden a lo despachado; con el histórico en CONFIRMED lo despachado era 0 y el
--   cargo quedaba oculto. No se usa «Enviar» de la app para no mover Bodega PT.
--
-- PARTE 2. OPV-83 ENVP-00179: no tenía envío ni cargo (la mercadería salió con el documento impreso desde la
--   orden). Se crea su envío histórico SENT con ese número, el cargo por despacho (precio por cantidad de las
--   líneas de la orden, igual que lo calcula la app) y el ajuste de envío de Q 30.00.
--   OJO: por líneas da Q 3,665.00; la nota de la orden dice «Total envio Q3395.00». Revisar antes de aplicar.
--   La fecha del cargo está en la tabla temporal lf_param, al inicio (por defecto la fecha de la orden).
--
-- PARTE 3. Descarga de RESERVA_LF, pieza por pieza, solo de lo ya despachado:
--   a) piezas recibidas de las órdenes de la parte 1 (OPV-66: 27, OPV-70: 28), que quedan ligadas a su envío;
--   b) piezas ligadas a un envío de Luis Felipe ya SENT/DELIVERED: «Enviar» solo cambia el estado del envío y
--      la reserva solo se descarga al cerrar la recepción en bodega, que nadie cierra (697 piezas de 16
--      órdenes, de OPV-68 a OPV-103).
--   Movimiento RESERVE_RELEASE por pieza, igual que el cierre de recepción (que después las salta: idempotente).
--   No se toca ninguna pieza sin despachar (queda OPC-219: 54) ni Bodega PT / Devoluciones.
--
-- No incluye los envíos directos ENVP-00230 y ENVP-00236: salen de Bodega PT y se despachan con «Enviar» en
-- «Envío directo LF» (ahí se descarga el stock y nace el cargo).
--
-- Respaldo en bk_lf_despacho_20261208_*. Termina en ROLLBACK: revisar la salida y cambiar a COMMIT.

-- Sin comandos de psql: corre igual en DataGrip, DBeaver o psql.

BEGIN;

-- Fecha en que salió ENVP-00179 (OPV-83): cambiarla aquí si no fue la fecha de la orden.
CREATE TEMP TABLE lf_param ON COMMIT DROP AS
SELECT DATE '2026-10-21' AS fecha_envp_179;

-- =============================================================================
-- 0. Antes
-- =============================================================================
SELECT po.code, po.status AS orden, s.id AS envio_id, s.shipment_number, s.status, s.sent_at, s.shipping_cost
FROM production_order po
LEFT JOIN product_shipment s ON s.production_order_id = po.id
WHERE po.code IN ('OPV-63', 'OPK-34', 'OPV-66', 'OPV-70', 'OPV-83')
ORDER BY po.code;

SELECT COALESCE(SUM(pil.quantity), 0) AS reserva_lf_antes
FROM product_inventory_location pil
JOIN locations l ON l.id = pil.location_id
WHERE l.code = 'RESERVA_LF';

-- =============================================================================
-- 1. Respaldo
-- =============================================================================
DROP TABLE IF EXISTS bk_lf_despacho_20261208_shipment;
CREATE TABLE bk_lf_despacho_20261208_shipment AS
SELECT s.* FROM product_shipment s
JOIN production_order po ON po.id = s.production_order_id
WHERE po.code IN ('OPV-63', 'OPK-34', 'OPV-66', 'OPV-70', 'OPV-83');

DROP TABLE IF EXISTS bk_lf_despacho_20261208_stock;
CREATE TABLE bk_lf_despacho_20261208_stock AS
SELECT pil.* FROM product_inventory_location pil
WHERE pil.location_id = (SELECT id FROM locations WHERE code = 'RESERVA_LF');

DROP TABLE IF EXISTS bk_lf_despacho_20261208_unit;
CREATE TABLE bk_lf_despacho_20261208_unit AS
SELECT u.* FROM production_order_warehouse_unit u
JOIN production_order po ON po.id = u.production_order_id
WHERE po.code IN ('OPV-66', 'OPV-70');

-- =============================================================================
-- 2. PARTE 1: históricos sin enviar -> SENT
-- =============================================================================
UPDATE product_shipment s
SET status     = 'SENT',
    sent_at    = s.created_at,
    notes      = 'ENVIO HISTORICO: orden anterior a Preparar envios, creado para cuentas por cobrar. Pasar a SENT si salio.',
    updated_at = now()
FROM production_order po
WHERE po.id = s.production_order_id
  AND (po.code, s.shipment_number) IN (('OPV-63', 'ENVP-00147'), ('OPK-34', 'ENVP-00148'),
                                       ('OPV-66', 'ENVP-00152'), ('OPV-70', 'ENVP-00158'))
  AND s.status = 'CONFIRMED'
  AND s.sent_at IS NULL
  -- es el único envío no anulado de la orden
  AND NOT EXISTS (
        SELECT 1 FROM product_shipment s2
        WHERE s2.production_order_id = s.production_order_id
          AND s2.id <> s.id
          AND s2.status NOT IN ('CANCELLED', 'DRAFT')
  )
  -- el cargo por orden sigue activo y sin envío asociado
  AND EXISTS (
        SELECT 1 FROM customer_account_entry e
        WHERE e.production_order_id = s.production_order_id
          AND e.entry_type = 'CHARGE'
          AND e.status = 'ACTIVE'
          AND e.product_shipment_id IS NULL
  );
-- Esperado: UPDATE 4

-- =============================================================================
-- 3. PARTE 2: OPV-83 / ENVP-00179 (envío histórico SENT + cargo + ajuste de envío)
-- =============================================================================
INSERT INTO product_shipment (production_order_id, shipment_number, status, notes, shipping_cost,
                              without_distribution, created_at, sent_at, updated_at)
SELECT po.id, 'ENVP-00179', 'SENT',
       'ENVIO HISTORICO: la mercaderia salio con el documento ENVP-00179 impreso desde la orden; se registra para cuentas por cobrar.',
       30.00, false,
       (SELECT fecha_envp_179 + time '12:00' FROM lf_param), (SELECT fecha_envp_179 + time '12:00' FROM lf_param), now()
FROM production_order po
WHERE po.code = 'OPV-83'
  AND po.vendor_shipment_number = 'ENVP-00179'
  AND po.status <> 'CANCELLED'
  AND NOT EXISTS (SELECT 1 FROM product_shipment s WHERE s.production_order_id = po.id)
  AND NOT EXISTS (SELECT 1 FROM product_shipment s WHERE s.shipment_number = 'ENVP-00179')
  AND NOT EXISTS (SELECT 1 FROM customer_account_entry e
                  WHERE e.production_order_id = po.id AND e.entry_type = 'CHARGE' AND e.status = 'ACTIVE');
-- Esperado: INSERT 0 1

INSERT INTO customer_account_entry (customer_id, entry_type, entry_date, amount, description,
                                    production_order_id, product_shipment_id, vendor_shipment_number,
                                    order_kind, status, invoice_number, document_number,
                                    created_at, updated_at)
SELECT po.customer_id, 'CHARGE', (SELECT fecha_envp_179 FROM lf_param),
       (SELECT ROUND(SUM(i.quantity * i.unit_price), 2) FROM production_order_item i WHERE i.production_order_id = po.id),
       'Despacho ENVP-00179',
       po.id, s.id, 'ENVP-00179', 'OPV', 'ACTIVE', 'ENVP-00179', po.code, now(), now()
FROM production_order po
JOIN product_shipment s ON s.production_order_id = po.id AND s.shipment_number = 'ENVP-00179' AND s.status = 'SENT'
WHERE po.code = 'OPV-83'
  AND po.customer_id IS NOT NULL
  AND NOT EXISTS (SELECT 1 FROM customer_account_entry e
                  WHERE e.production_order_id = po.id AND e.entry_type = 'CHARGE' AND e.status = 'ACTIVE')
  -- todas las líneas tienen precio: el cargo es el total de la orden
  AND NOT EXISTS (SELECT 1 FROM production_order_item i
                  WHERE i.production_order_id = po.id AND COALESCE(i.quantity, 0) > 0
                    AND COALESCE(i.unit_price, 0) <= 0);
-- Esperado: INSERT 0 1 (Q 3,665.00)

INSERT INTO customer_account_entry (customer_id, entry_type, entry_date, amount, applied_to_entry_id,
                                    production_order_id, product_shipment_id, vendor_shipment_number,
                                    order_kind, status, invoice_number, document_number,
                                    created_at, updated_at)
SELECT c.customer_id, 'CHARGE_ADJUSTMENT', c.entry_date, s.shipping_cost, c.id,
       c.production_order_id, c.product_shipment_id, c.vendor_shipment_number,
       c.order_kind, 'ACTIVE', c.invoice_number, c.document_number, now(), now()
FROM customer_account_entry c
JOIN product_shipment s ON s.id = c.product_shipment_id
WHERE c.entry_type = 'CHARGE' AND c.status = 'ACTIVE'
  AND s.shipment_number = 'ENVP-00179'
  AND s.shipping_cost > 0
  AND NOT EXISTS (SELECT 1 FROM customer_account_entry a
                  WHERE a.entry_type = 'CHARGE_ADJUSTMENT' AND a.status = 'ACTIVE'
                    AND a.product_shipment_id = c.product_shipment_id);
-- Esperado: INSERT 0 1 (Q 30.00)

-- =============================================================================
-- 4. PARTE 3: descarga de RESERVA_LF solo de lo ya despachado
-- =============================================================================

-- Mueve una cantidad en una ubicación (con talla opcional) y deja la fila de kardex encadenada.
-- Misma función de scripts/fix-inventario-reserva-lf-y-origen.sql (corrida en producción el 2026-10-27).
CREATE OR REPLACE FUNCTION pg_temp.inv_move(
    p_product bigint, p_color bigint, p_loc bigint, p_delta numeric, p_size text,
    p_mtype text, p_reftype text, p_refid bigint, p_refnum text, p_desc text, p_line bigint
) RETURNS void AS $$
DECLARE
    v_row product_inventory_location%ROWTYPE;
    v_before numeric;
    v_after numeric;
    v_sizes jsonb;
    v_cur numeric;
BEGIN
    SELECT * INTO v_row FROM product_inventory_location
    WHERE product_id = p_product AND location_id = p_loc AND color_id IS NOT DISTINCT FROM p_color
    FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Sin fila de stock: producto % color % ubicación %', p_product, p_color, p_loc;
    END IF;
    v_before := v_row.quantity;
    v_after := v_before + p_delta;
    IF v_after < 0 THEN
        RAISE EXCEPTION 'Stock negativo (% -> %) producto % color % ubicación %', v_before, v_after, p_product, p_color, p_loc;
    END IF;
    v_sizes := CASE WHEN v_row.sizes_data IS NULL OR v_row.sizes_data = '' THEN NULL ELSE v_row.sizes_data::jsonb END;
    IF p_size IS NOT NULL AND p_size <> '' THEN
        v_cur := COALESCE((v_sizes ->> p_size)::numeric, 0);
        IF v_cur + p_delta < 0 THEN
            RAISE EXCEPTION 'Talla % negativa (% -> %) producto % ubicación %', p_size, v_cur, v_cur + p_delta, p_product, p_loc;
        END IF;
        v_sizes := jsonb_set(COALESCE(v_sizes, '{}'::jsonb), ARRAY[p_size], to_jsonb(v_cur + p_delta), true);
    END IF;
    UPDATE product_inventory_location
       SET quantity = v_after,
           sizes_data = CASE WHEN v_sizes IS NULL THEN sizes_data ELSE v_sizes::text END,
           updated_at = now()
     WHERE id = v_row.id;
    INSERT INTO product_inventory_kardex (created_at, description, location_id, movement_date, movement_type,
                                          product_id, quantity, quantity_after, quantity_before,
                                          reference_id, reference_number, reference_type, color_id,
                                          size_label, reference_line_id)
    VALUES (now(), p_desc, p_loc, now(), p_mtype, p_product, p_delta, v_after, v_before,
            p_refid, p_refnum, p_reftype, p_color, NULLIF(p_size, ''), p_line);
END;
$$ LANGUAGE plpgsql;

-- Piezas a descargar: entraron a la reserva, no han salido y ya fueron despachadas.
DROP TABLE IF EXISTS bk_lf_despacho_20261208_piezas;
CREATE TABLE bk_lf_despacho_20261208_piezas AS
SELECT u.id AS unit_id, po.id AS po_id, po.code AS po_code, u.unit_label,
       k.id AS entry_kardex_id, k.product_id, k.color_id, NULLIF(k.size_label, '') AS size_label,
       s.id AS shipment_id, s.shipment_number, s.sent_at,
       (u.shipped_at IS NULL) AS marcar_unidad
FROM production_order_warehouse_unit u
JOIN production_order po ON po.id = u.production_order_id
JOIN product_inventory_kardex k ON k.reference_type = 'PRODUCTION_ORDER_WH_UNIT' AND k.reference_id = u.id
     AND k.location_id = (SELECT id FROM locations WHERE code = 'RESERVA_LF')
     AND k.movement_type IN ('PRODUCTION_ENTRY', 'RESERVE_TRANSFER_IN') AND k.quantity = 1
JOIN product_shipment s ON s.production_order_id = po.id AND s.status IN ('SENT', 'DELIVERED')
     AND s.location_id IS NULL
WHERE u.receipt_status = 'RECEIVED'
  AND UPPER(COALESCE(po.seller_name, '')) LIKE '%LUIS FELIPE%'
  AND NOT EXISTS (SELECT 1 FROM product_inventory_kardex m
                  WHERE m.reference_type = 'PRODUCTION_ORDER_WH_UNIT' AND m.reference_id = u.id
                    AND m.movement_type = 'RESERVE_RELEASE')
  AND (
        -- b) pieza ligada a un envío ya despachado
        (u.shipment_ref_type = 'PRODUCT_SHIPMENT' AND u.shipment_ref_id = s.id)
        -- a) pieza recibida sin envío de una orden cuyo histórico (toda la orden) ya salió
        OR (u.shipped_at IS NULL AND u.shipment_ref_type IS NULL
            AND po.code IN ('OPV-63', 'OPK-34', 'OPV-66', 'OPV-70', 'OPV-83')
            AND s.notes LIKE '%ENVIO HISTORICO%')
  );

-- Cada pieza una sola vez (0 filas)
SELECT unit_id, COUNT(*) FROM bk_lf_despacho_20261208_piezas GROUP BY unit_id HAVING COUNT(*) > 1;

-- Lo que se va a descargar, por orden
SELECT po_code, shipment_number, sent_at::date AS salio, COUNT(*) AS piezas,
       COUNT(*) FILTER (WHERE marcar_unidad) AS se_ligan_al_envio
FROM bk_lf_despacho_20261208_piezas
GROUP BY po_code, shipment_number, sent_at::date
ORDER BY po_code;

DO $$
DECLARE
    v_res bigint := (SELECT id FROM locations WHERE code = 'RESERVA_LF');
    r record;
    v_released int := 0;
BEGIN
    IF EXISTS (SELECT 1 FROM bk_lf_despacho_20261208_piezas GROUP BY unit_id HAVING COUNT(*) > 1) THEN
        RAISE EXCEPTION 'Hay piezas repetidas en la lista; no se descarga nada.';
    END IF;
    FOR r IN SELECT * FROM bk_lf_despacho_20261208_piezas ORDER BY po_code, unit_id LOOP
        PERFORM pg_temp.inv_move(r.product_id, r.color_id, v_res, -1, r.size_label, 'RESERVE_RELEASE',
                                 'PRODUCTION_ORDER_WH_UNIT', r.unit_id, r.po_code || '-WH-UNIT-' || r.unit_id,
                                 'Entrega a vendedor: envío ' || r.shipment_number || ' despachado el '
                                     || to_char(r.sent_at, 'DD/MM/YYYY') || ': ' || COALESCE(r.unit_label, ''),
                                 r.unit_id);
        IF r.marcar_unidad THEN
            UPDATE production_order_warehouse_unit
               SET shipped_at = now(), shipment_ref_type = 'PRODUCT_SHIPMENT', shipment_ref_id = r.shipment_id
             WHERE id = r.unit_id AND shipped_at IS NULL;
        END IF;
        v_released := v_released + 1;
    END LOOP;
    RAISE NOTICE 'Reserva LF: % piezas descargadas', v_released;
END $$;
-- Esperado (copia del 2026-12-07): 752 piezas

-- =============================================================================
-- 5. Verificación
-- =============================================================================
-- 5a. Envíos de las cinco órdenes: todos SENT
SELECT po.code, s.shipment_number, s.status, s.sent_at, s.shipping_cost
FROM production_order po
JOIN product_shipment s ON s.production_order_id = po.id
WHERE po.code IN ('OPV-63', 'OPK-34', 'OPV-66', 'OPV-70', 'OPV-83')
ORDER BY po.code;

-- 5b. Cargo y ajuste de OPV-83
SELECT e.id, e.entry_type, e.entry_date, e.amount, e.invoice_number, e.document_number, e.applied_to_entry_id
FROM customer_account_entry e
JOIN production_order po ON po.id = e.production_order_id
WHERE po.code = 'OPV-83'
ORDER BY e.id;

-- 5c. Lo que queda en la reserva, por orden (esperado: solo piezas sin despachar)
SELECT po.code, po.status, COUNT(*) AS piezas_en_reserva
FROM production_order_warehouse_unit u
JOIN production_order po ON po.id = u.production_order_id
WHERE EXISTS (SELECT 1 FROM product_inventory_kardex k
              WHERE k.reference_type = 'PRODUCTION_ORDER_WH_UNIT' AND k.reference_id = u.id
                AND k.location_id = (SELECT id FROM locations WHERE code = 'RESERVA_LF')
                AND k.movement_type IN ('PRODUCTION_ENTRY', 'RESERVE_TRANSFER_IN'))
  AND NOT EXISTS (SELECT 1 FROM product_inventory_kardex m
                  WHERE m.reference_type = 'PRODUCTION_ORDER_WH_UNIT' AND m.reference_id = u.id
                    AND m.movement_type = 'RESERVE_RELEASE')
GROUP BY po.code, po.status
ORDER BY po.code;

SELECT COALESCE(SUM(pil.quantity), 0) AS reserva_lf_despues
FROM product_inventory_location pil
JOIN locations l ON l.id = pil.location_id
WHERE l.code = 'RESERVA_LF';

-- 5d. Stock de la reserva = suma de su kardex (0 filas)
SELECT pil.product_id, pil.color_id, pil.quantity AS stock, COALESCE(k.suma, 0) AS kardex
FROM product_inventory_location pil
LEFT JOIN (SELECT product_id, color_id, SUM(quantity) AS suma
           FROM product_inventory_kardex
           WHERE location_id = (SELECT id FROM locations WHERE code = 'RESERVA_LF')
           GROUP BY product_id, color_id) k
       ON k.product_id = pil.product_id AND k.color_id IS NOT DISTINCT FROM pil.color_id
WHERE pil.location_id = (SELECT id FROM locations WHERE code = 'RESERVA_LF')
  AND pil.quantity <> COALESCE(k.suma, 0);

-- 5e. Cadena del kardex de la reserva: cada movimiento parte del saldo anterior (0 filas)
SELECT * FROM (
    SELECT k.id, k.product_id, k.color_id, k.quantity_before, k.quantity, k.quantity_after,
           LAG(k.quantity_after) OVER (PARTITION BY k.product_id, k.color_id ORDER BY k.id) AS saldo_anterior
    FROM product_inventory_kardex k
    WHERE k.location_id = (SELECT id FROM locations WHERE code = 'RESERVA_LF')
) x
WHERE x.quantity_before + x.quantity <> x.quantity_after
   OR (x.saldo_anterior IS NOT NULL AND x.saldo_anterior <> x.quantity_before);

-- 5f. Ninguna talla negativa ni saldo negativo en la reserva (0 filas)
SELECT pil.id, pil.product_id, pil.color_id, pil.quantity, pil.sizes_data
FROM product_inventory_location pil
WHERE pil.location_id = (SELECT id FROM locations WHERE code = 'RESERVA_LF')
  AND (pil.quantity < 0 OR pil.sizes_data LIKE '%-%');

ROLLBACK;
