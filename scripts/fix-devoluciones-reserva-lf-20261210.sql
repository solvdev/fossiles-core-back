-- =====================================================================================
-- Corrección de inventario: Devoluciones y bodega de Luis Felipe (auditoría 2026-12-10)
-- =====================================================================================
-- Corre en DataGrip o psql. Es idempotente: correrlo dos veces no repite nada.
-- TERMINA EN ROLLBACK: revise los resultados del final y cambie la última línea a COMMIT.
--
-- 1. FOSS-20 NEGRO en Devoluciones: la corrección manual del 19-nov (ENVL-01689, talla 38) bajó el
--    total pero no la talla; la siguiente salida recalculó el total desde las tallas y «devolvió» la
--    pieza. Stock 2 (38 y 42) contra kardex 1. Se quita la talla 38, que ya salió.
-- 2. Venta mixta (una línea de inventario + una mandada a producir): la pieza producida entró a
--    bodega, se marcó enviada y nunca se descontó. Se registra su salida.
-- 3. Entradas de producción sin talla en el kardex (cinchos): se les pone la talla de la pieza para
--    que el kardex por talla cuadre. No cambia el stock.

BEGIN;

-- ---------- 1. FOSS-20 NEGRO, talla 38, Devoluciones ----------
UPDATE product_inventory_kardex k
   SET size_label = '38'
 WHERE k.id = 34305
   AND k.reference_type = 'ONLINE_SALE_PREPARE' AND k.reference_id = 2544
   AND coalesce(trim(k.size_label), '') = '';

UPDATE product_inventory_kardex k
   SET quantity_before = 2, quantity_after = 1
 WHERE k.id = 35278
   AND k.reference_type = 'ONLINE_SALE_PREPARE' AND k.reference_id = 2729
   AND k.quantity = -1 AND k.quantity_before = 2 AND k.quantity_after = 2;

UPDATE product_inventory_location pil
   SET sizes_data = (pil.sizes_data::jsonb - '38')::text,
       quantity   = pil.quantity - 1,
       updated_at = now()
  FROM locations l, product p
 WHERE l.id = pil.location_id AND l.code = 'DEVOLUCION'
   AND p.id = pil.product_id AND p.code = 'FOSS-20'
   AND pil.color_id = 3
   AND coalesce(pil.sizes_data, '') LIKE '{%'
   AND (pil.sizes_data::jsonb ->> '38')::numeric = 1
   AND pil.quantity - 1 = (SELECT coalesce(sum(k.quantity), 0) FROM product_inventory_kardex k
                            WHERE k.location_id = pil.location_id AND k.product_id = pil.product_id
                              AND k.color_id = pil.color_id);

-- ---------- 2. Piezas producidas de ventas mixtas, enviadas sin salida ----------
DO $$
DECLARE
    r        record;
    v_row    product_inventory_location%ROWTYPE;
    v_sizes  jsonb;
    v_size   text;
    v_have   numeric;
    v_done   int := 0;
BEGIN
    FOR r IN
        SELECT w.id AS unit_id, w.unit_label, nullif(trim(w.size_key), '') AS size_key,
               pi.product_id, pi.color_id, s.id AS sale_id,
               coalesce(nullif(trim(s.shipment_number), ''), s.sale_number) AS ref_number,
               s.customer_name, en.location_id
          FROM production_order_warehouse_unit w
          JOIN production_order_item pi ON pi.id = w.production_order_item_id
          JOIN online_sale s ON s.id = pi.online_sale_id
          JOIN product_inventory_kardex en ON en.reference_type = 'PRODUCTION_ORDER_WH_UNIT'
               AND en.reference_id = w.id AND en.movement_type = 'PRODUCTION_ENTRY'
          JOIN locations l ON l.id = en.location_id AND l.code IN ('BODEGA_PT', 'DEVOLUCION')
         WHERE w.receipt_status = 'RECEIVED'
           AND w.received_at >= DATE '2026-10-27'
           AND w.shipment_ref_type = 'ONLINE_SALE' AND w.shipped_at IS NOT NULL
           AND s.status IN ('ENVIADO', 'ENTREGADO')
           -- la venta tiene otra línea que sí salió de inventario (venta mixta)...
           AND EXISTS (SELECT 1 FROM product_inventory_kardex k
                        WHERE k.reference_type = 'ONLINE_SALE_PREPARE' AND k.reference_id = s.id)
           -- ...pero de este producto no salió nada con esta venta
           AND NOT EXISTS (SELECT 1 FROM product_inventory_kardex k
                            WHERE k.reference_type IN ('ONLINE_SALE_PREPARE', 'ONLINE_SALE_DISPATCH')
                              AND k.reference_id = s.id AND k.product_id = pi.product_id)
           -- ni la pieza se movió después (p. ej. anulación a Devoluciones)
           AND NOT EXISTS (SELECT 1 FROM product_inventory_kardex k
                            WHERE k.reference_type = 'ONLINE_SALE_WH_RETURN' AND k.reference_line_id = w.id)
         ORDER BY w.id
    LOOP
        SELECT * INTO v_row FROM product_inventory_location
         WHERE location_id = r.location_id AND product_id = r.product_id
           AND color_id IS NOT DISTINCT FROM r.color_id
         FOR UPDATE;
        IF NOT FOUND THEN
            RAISE NOTICE 'Pieza % (venta %): sin fila de stock, se omite', r.unit_label, r.ref_number;
            CONTINUE;
        END IF;

        v_sizes := CASE WHEN coalesce(v_row.sizes_data, '') LIKE '{%' THEN v_row.sizes_data::jsonb ELSE '{}'::jsonb END;
        IF v_sizes <> '{}'::jsonb THEN
            v_size := r.size_key;
            v_have := coalesce((v_sizes ->> v_size)::numeric, 0);
            IF v_size IS NULL OR v_have < 1 THEN
                RAISE NOTICE 'Pieza % (venta %): no hay talla % en bodega, se omite (revisar a mano)',
                    r.unit_label, r.ref_number, coalesce(v_size, '(sin talla)');
                CONTINUE;
            END IF;
            v_sizes := CASE WHEN v_have - 1 = 0 THEN v_sizes - v_size
                            ELSE jsonb_set(v_sizes, ARRAY[v_size], to_jsonb(v_have - 1)) END;
        ELSIF v_row.quantity < 1 THEN
            RAISE NOTICE 'Pieza % (venta %): sin existencia en bodega, se omite (revisar a mano)',
                r.unit_label, r.ref_number;
            CONTINUE;
        END IF;

        UPDATE product_inventory_location
           SET quantity = v_row.quantity - 1,
               sizes_data = CASE WHEN coalesce(v_row.sizes_data, '') LIKE '{%' THEN v_sizes::text ELSE sizes_data END,
               updated_at = now()
         WHERE id = v_row.id;

        INSERT INTO product_inventory_kardex
            (created_at, movement_date, location_id, product_id, color_id, size_label, movement_type,
             quantity, quantity_before, quantity_after, reference_type, reference_id, reference_number,
             reference_line_id, description)
        VALUES
            (now(), now(), r.location_id, r.product_id, r.color_id, r.size_key, 'ONLINE_SALE_DISPATCH',
             -1, v_row.quantity, v_row.quantity - 1, 'ONLINE_SALE_DISPATCH', r.sale_id, r.ref_number,
             r.unit_id,
             left('Corrección: despacho venta en línea ' || r.ref_number
                  || coalesce(' · cliente ' || nullif(trim(r.customer_name), ''), '')
                  || ' · pieza producida ' || r.unit_label
                  || ' de una venta mixta que se envió sin descontar de bodega', 500));
        v_done := v_done + 1;
    END LOOP;
    RAISE NOTICE 'Piezas de venta mixta descontadas: %', v_done;
END $$;

-- ---------- 3. Talla en las entradas de producción del kardex ----------
UPDATE product_inventory_kardex k
   SET size_label = trim(w.size_key)
  FROM production_order_warehouse_unit w
 WHERE k.reference_type = 'PRODUCTION_ORDER_WH_UNIT' AND k.reference_id = w.id
   AND k.movement_type = 'PRODUCTION_ENTRY'
   AND coalesce(trim(k.size_label), '') = ''
   AND coalesce(trim(w.size_key), '') <> ''
   -- solo productos que llevan existencia por talla (cinchos)
   AND EXISTS (SELECT 1 FROM product_inventory_location x
                WHERE x.product_id = k.product_id AND coalesce(x.sizes_data, '') LIKE '{"%');

-- ---------- Comprobación: debe salir vacío ----------
SELECT 'stock distinto al kardex' AS revisar, l.code AS bodega, p.code AS producto,
       coalesce(s.color_id, k.color_id) AS color_id, s.quantity AS stock, k.q AS kardex
  FROM (SELECT location_id, product_id, color_id, quantity FROM product_inventory_location) s
  FULL JOIN (SELECT location_id, product_id, color_id, sum(quantity) q FROM product_inventory_kardex GROUP BY 1, 2, 3) k
         ON k.location_id = s.location_id AND k.product_id = s.product_id AND k.color_id IS NOT DISTINCT FROM s.color_id
  JOIN locations l ON l.id = coalesce(s.location_id, k.location_id) AND l.code IN ('BODEGA_PT', 'DEVOLUCION', 'RESERVA_LF')
  JOIN product p ON p.id = coalesce(s.product_id, k.product_id)
 WHERE coalesce(s.quantity, 0) <> coalesce(k.q, 0);

ROLLBACK;  -- cambie a COMMIT cuando la comprobación salga vacía
