-- =====================================================================================
-- Auditoría de Devoluciones y de la bodega de Luis Felipe (RESERVA_LF)
-- =====================================================================================
-- Solo lectura. Corre en DataGrip o psql. Cada consulta debe salir VACÍA; lo que salga es un
-- descuadre por revisar. Cubre todas las cargas y descargas de las dos bodegas:
--   Devoluciones: reintegros de kiosko, devoluciones/cambios/anulaciones de venta en línea,
--                 piezas de OPI o de ventas anuladas, ajustes, envíos (kiosko, internos, directos LF)
--                 y despachos de venta en línea.
--   Bodega LF:    recepción de piezas de OPV/OPC, entrega al despachar el envío o al cerrar la
--                 recepción, regreso al anular/regresar el envío y paso de la venta directa.

-- 1. Stock distinto a la suma de su kardex
SELECT '1 stock distinto al kardex' AS regla, l.code AS bodega, p.code AS producto,
       coalesce(s.color_id, k.color_id) AS color_id, s.quantity AS stock, k.q AS kardex
  FROM (SELECT location_id, product_id, color_id, quantity FROM product_inventory_location) s
  FULL JOIN (SELECT location_id, product_id, color_id, sum(quantity) q FROM product_inventory_kardex GROUP BY 1, 2, 3) k
         ON k.location_id = s.location_id AND k.product_id = s.product_id AND k.color_id IS NOT DISTINCT FROM s.color_id
  JOIN locations l ON l.id = coalesce(s.location_id, k.location_id) AND l.code IN ('DEVOLUCION', 'RESERVA_LF')
  JOIN product p ON p.id = coalesce(s.product_id, k.product_id)
 WHERE coalesce(s.quantity, 0) <> coalesce(k.q, 0);

-- 2. Total distinto a la suma de sus tallas, o existencia negativa
SELECT '2 total distinto a tallas o negativo' AS regla, l.code AS bodega, p.code AS producto, pil.color_id,
       pil.quantity, pil.sizes_data
  FROM product_inventory_location pil
  JOIN locations l ON l.id = pil.location_id AND l.code IN ('DEVOLUCION', 'RESERVA_LF')
  JOIN product p ON p.id = pil.product_id
 WHERE pil.quantity < 0
    OR pil.sizes_data ~ '-[0-9]'
    OR (coalesce(pil.sizes_data, '') LIKE '{"%'
        AND pil.quantity <> (SELECT coalesce(sum(value::numeric), 0) FROM json_each_text(pil.sizes_data::json)));

-- 3. Kardex por talla distinto a la existencia por talla (cinchos)
WITH s AS (
    SELECT pil.location_id, pil.product_id, pil.color_id, e.key AS talla, e.value::numeric AS q
      FROM product_inventory_location pil
      JOIN locations l ON l.id = pil.location_id AND l.code IN ('DEVOLUCION', 'RESERVA_LF'),
           json_each_text(pil.sizes_data::json) e
     WHERE coalesce(pil.sizes_data, '') LIKE '{"%'),
k AS (
    SELECT k.location_id, k.product_id, k.color_id, coalesce(nullif(trim(k.size_label), ''), '(sin talla)') AS talla,
           sum(k.quantity) AS q
      FROM product_inventory_kardex k
      JOIN locations l ON l.id = k.location_id AND l.code IN ('DEVOLUCION', 'RESERVA_LF')
     WHERE EXISTS (SELECT 1 FROM product_inventory_location x
                    WHERE x.product_id = k.product_id AND coalesce(x.sizes_data, '') LIKE '{"%')
     GROUP BY 1, 2, 3, 4)
SELECT '3 talla: stock distinto al kardex' AS regla, l.code AS bodega, p.code AS producto,
       coalesce(s.color_id, k.color_id) AS color_id, coalesce(s.talla, k.talla) AS talla, s.q AS stock, k.q AS kardex
  FROM s FULL JOIN k ON k.location_id = s.location_id AND k.product_id = s.product_id
                    AND k.color_id IS NOT DISTINCT FROM s.color_id AND k.talla = s.talla
  JOIN locations l ON l.id = coalesce(s.location_id, k.location_id)
  JOIN product p ON p.id = coalesce(s.product_id, k.product_id)
 WHERE coalesce(s.q, 0) <> coalesce(k.q, 0)
 ORDER BY 2, 3, 4, 5;

-- 4. Cadena del kardex rota: el «antes» no es el «después» anterior, o antes + cantidad <> después
WITH x AS (
    SELECT k.*, lag(k.quantity_after) OVER (PARTITION BY k.location_id, k.product_id, k.color_id ORDER BY k.id) AS prev_after
      FROM product_inventory_kardex k
      JOIN locations l ON l.id = k.location_id AND l.code IN ('DEVOLUCION', 'RESERVA_LF'))
SELECT '4 cadena de saldos rota' AS regla, x.id AS kardex_id, x.created_at, x.location_id, x.product_id, x.color_id,
       x.movement_type, x.quantity, x.prev_after, x.quantity_before, x.quantity_after
  FROM x
 WHERE (x.prev_after IS NOT NULL AND x.prev_after <> x.quantity_before)
    OR x.quantity_before + x.quantity <> x.quantity_after;

-- 5. Bodega LF: pieza con saldo que no es una pieza recibida y sin entregar (o al revés)
WITH u AS (
    SELECT k.reference_id AS unit_id, sum(k.quantity) AS net
      FROM product_inventory_kardex k
      JOIN locations l ON l.id = k.location_id AND l.code = 'RESERVA_LF'
     WHERE k.reference_type = 'PRODUCTION_ORDER_WH_UNIT'
     GROUP BY 1)
SELECT '5 pieza LF fuera de lugar' AS regla, u.unit_id, po.code AS orden, w.unit_label, w.receipt_status,
       w.shipped_at, w.shipment_ref_type, u.net AS saldo_en_bodega_lf,
       CASE WHEN w.id IS NULL THEN 'el kardex apunta a una pieza que ya no existe'
            WHEN u.net > 0 AND w.shipped_at IS NOT NULL AND w.shipment_ref_type = 'VENDOR_DELIVERY' THEN 'entregada al cerrar recepción pero sigue con saldo'
            WHEN u.net > 0 AND w.shipped_at IS NOT NULL AND s.status IN ('SENT', 'DELIVERED') THEN 'su envío ya salió pero sigue con saldo'
            WHEN u.net <> 0 AND u.net <> 1 THEN 'saldo distinto de 0 o 1'
            WHEN u.net = 1 AND w.receipt_status <> 'RECEIVED' THEN 'con saldo sin estar recibida'
       END AS motivo
  FROM u
  LEFT JOIN production_order_warehouse_unit w ON w.id = u.unit_id
  LEFT JOIN production_order po ON po.id = w.production_order_id
  LEFT JOIN product_shipment s ON w.shipment_ref_type = 'PRODUCT_SHIPMENT' AND s.id = w.shipment_ref_id
 WHERE w.id IS NULL
    OR (u.net > 0 AND w.shipped_at IS NOT NULL AND (w.shipment_ref_type = 'VENDOR_DELIVERY' OR s.status IN ('SENT', 'DELIVERED')))
    OR u.net NOT IN (0, 1)
    OR (u.net = 1 AND w.receipt_status <> 'RECEIVED');

-- 6. Bodega LF: la venta directa debe entrar y salir lo mismo (su saldo es cero por envío)
SELECT '6 venta directa LF con saldo' AS regla, k.reference_id AS envio_id, k.reference_number, sum(k.quantity) AS saldo
  FROM product_inventory_kardex k
 WHERE k.reference_type = 'DIRECT_SALE_RESERVE'
 GROUP BY 1, 2, 3
HAVING sum(k.quantity) <> 0;

-- 7. Envío enviado o recibido cuya salida de bodega no es lo que dice el envío (desde el corte 2026-10-16).
--    No aplica a los envíos de OPV/OPC de Luis Felipe (salen de su bodega, regla 5) ni a cinchos de Entrecueros.
WITH d AS (SELECT shipment_id, sum(quantity) AS q FROM product_shipment_detail GROUP BY 1),
k AS (SELECT k.reference_id AS shipment_id, -sum(k.quantity) AS q
        FROM product_inventory_kardex k
        JOIN locations l ON l.id = k.location_id AND l.code IN ('BODEGA_PT', 'DEVOLUCION')
       WHERE k.reference_type = 'SHIPMENT'
       GROUP BY 1)
SELECT '7 envío: salida distinta al detalle' AS regla, s.id, s.shipment_number, s.status, po.code AS orden,
       d.q AS detalle, coalesce(k.q, 0) AS salio_de_bodega
  FROM product_shipment s
  LEFT JOIN d ON d.shipment_id = s.id
  LEFT JOIN k ON k.shipment_id = s.id
  LEFT JOIN production_order po ON po.id = s.production_order_id
 WHERE s.created_at >= DATE '2026-10-16'
   AND ((s.status IN ('SENT', 'DELIVERED') AND coalesce(k.q, 0) <> coalesce(d.q, 0) AND s.production_order_id IS NULL)
     OR (s.status NOT IN ('SENT', 'DELIVERED') AND coalesce(k.q, 0) <> 0))
 ORDER BY s.id;

-- 8. Reintegro de kiosko a bodega sin su entrada (o con otra cantidad)
SELECT '8 reintegro de kiosko sin entrada' AS regla, m.id AS movimiento_kiosko, m.created_at, m.quantity,
       coalesce(k.q, 0) AS entro_a_bodega
  FROM kiosco_movement m
  LEFT JOIN (SELECT reference_id, sum(quantity) AS q FROM product_inventory_kardex
              WHERE reference_type = 'KIOSK_DEPOSIT_RETURN' GROUP BY 1) k ON k.reference_id = m.id
 WHERE m.movement_type = 'DEVOLUCION_DEPOSITO'
   AND m.created_at >= DATE '2026-10-15'
   AND coalesce(k.q, 0) <> abs(m.quantity);

-- 9. Venta en línea: lo que sigue fuera de bodega no coincide con su estado (movidas desde el corte).
--    ENVIADO debe tener fuera lo vendido; DEVOLUCION/ANULADA no debe tener nada fuera.
WITH k AS (
    SELECT reference_id AS sale_id, -sum(quantity) AS fuera
      FROM product_inventory_kardex
     WHERE reference_type IN ('ONLINE_SALE_PREPARE', 'ONLINE_SALE_DISPATCH', 'ONLINE_SALE_RETURN',
                              'ONLINE_SALE_EXCHANGE_RETURN', 'ONLINE_SALE_WH_RETURN')
     GROUP BY 1),
it AS (SELECT online_sale_id AS sale_id, sum(quantity) AS piezas FROM online_sale_item GROUP BY 1),
pend AS (  -- piezas mandadas a producir que aún no llegan a bodega: saldrán al recibirse
    SELECT pi.online_sale_id AS sale_id, count(*) AS piezas
      FROM production_order_item pi
      JOIN production_order_warehouse_unit w ON w.production_order_item_id = pi.id
     WHERE pi.online_sale_id IS NOT NULL AND w.receipt_status <> 'RECEIVED'
     GROUP BY 1)
SELECT '9 venta en línea: salida distinta a su estado' AS regla, s.id, s.sale_number, s.shipment_number, s.status,
       coalesce(it.piezas, s.quantity) AS piezas, k.fuera AS fuera_de_bodega, coalesce(pend.piezas, 0) AS sin_recibir
  FROM online_sale s
  JOIN k ON k.sale_id = s.id
  LEFT JOIN it ON it.sale_id = s.id
  LEFT JOIN pend ON pend.sale_id = s.id
 WHERE s.created_at >= DATE '2026-10-15'
   AND ((s.status IN ('ENVIADO', 'ENTREGADO') AND k.fuera + coalesce(pend.piezas, 0) <> coalesce(it.piezas, s.quantity))
     OR (s.status IN ('DEVOLUCION', 'ANULADA') AND k.fuera <> 0))
 ORDER BY s.id;

-- 10. Pieza producida para una venta en línea, marcada como enviada y sin salida de bodega
SELECT '10 pieza enviada sin salida' AS regla, po.code AS orden, w.id AS unit_id, w.unit_label, s.id AS venta_id,
       s.shipment_number, s.status
  FROM production_order_warehouse_unit w
  JOIN production_order_item pi ON pi.id = w.production_order_item_id
  JOIN production_order po ON po.id = w.production_order_id
  JOIN online_sale s ON s.id = pi.online_sale_id
 WHERE w.receipt_status = 'RECEIVED' AND w.received_at >= DATE '2026-10-27'
   AND w.shipment_ref_type = 'ONLINE_SALE' AND w.shipped_at IS NOT NULL
   AND s.status IN ('ENVIADO', 'ENTREGADO')
   AND NOT EXISTS (SELECT 1 FROM product_inventory_kardex k
                    WHERE k.reference_type IN ('ONLINE_SALE_PREPARE', 'ONLINE_SALE_DISPATCH')
                      AND k.reference_id = s.id AND k.product_id = pi.product_id AND k.quantity < 0)
 ORDER BY w.id;
