-- OPL-1772 (orden id 2667) · venta en línea #185 (id 3028) · BOLSO TANIA NEGRO · Silvia campollo
--
-- El 2026-12-21 11:19 bodega la recibió en PT y la despachó (ENVL-02174) por error: la pieza no se ha
-- producido (tarea TK-10205 sigue PENDING). Este script la regresa a producción:
--   · venta      ENVIADO   -> EN_PRODUCCION (sin fecha de despacho)
--   · orden      COMPLETED -> IN_PROGRESS
--   · pieza de bodega 47452: RECEIVED + enviada -> PENDING, sin envío
--   · línea de la orden: recibido en bodega 1 -> 0
--
-- NO toca existencias ni kardex. El error dejó +1 (recepción, kardex 57482) y -1 (despacho, kardex 57483)
-- en Bodega PT: neto cero. Cuando la pieza real se reciba y se despache, el sistema ve esos dos movimientos
-- (mismo id de pieza) y no los repite, así que el stock de Bodega PT queda igual que hoy.
--
-- Se conserva el número de envío ENVL-02174 y la guía FD48775890.
-- Idempotente: si ya se corrió, no cambia nada.

BEGIN;

DO $$
DECLARE
    v_sale_status text;
    v_po_status   text;
    v_task_status text;
BEGIN
    SELECT status INTO v_sale_status FROM online_sale WHERE id = 3028 AND sale_number = '185';
    SELECT status INTO v_po_status FROM production_order WHERE id = 2667 AND code = 'OPL-1772';
    IF v_sale_status IS NULL OR v_po_status IS NULL THEN
        RAISE EXCEPTION 'No se encontró la venta 3028 (#185) o la orden 2667 (OPL-1772).';
    END IF;

    IF v_sale_status = 'EN_PRODUCCION' AND v_po_status <> 'COMPLETED' THEN
        RAISE NOTICE 'Ya estaba regresada a producción; no se cambia nada.';
        RETURN;
    END IF;
    IF v_sale_status <> 'ENVIADO' THEN
        RAISE EXCEPTION 'La venta #185 está en % y se esperaba ENVIADO. Revisar antes de correr.', v_sale_status;
    END IF;

    SELECT t.status INTO v_task_status
      FROM task t JOIN task_item ti ON ti.task_id = t.id
     WHERE ti.production_order_item_id = 12883
     ORDER BY t.id DESC LIMIT 1;
    IF v_task_status IN ('COMPLETED', 'AWAITING_WAREHOUSE') THEN
        RAISE EXCEPTION 'La tarea de la pieza ya está %: la pieza sí se produjo. No se regresa.', v_task_status;
    END IF;

    UPDATE online_sale
       SET status = 'EN_PRODUCCION',
           dispatched_at = NULL,
           observations = btrim(coalesce(observations, '')
               || CASE WHEN coalesce(btrim(observations), '') = '' THEN '' ELSE ' | ' END
               || 'ENVÍO ANULADO: se marcó enviado por error el 21/12, la pieza no se había producido → EN_PRODUCCION'),
           updated_at = now()
     WHERE id = 3028;

    UPDATE production_order
       SET status = 'IN_PROGRESS', updated_at = now()
     WHERE id = 2667;

    UPDATE production_order_warehouse_unit
       SET receipt_status = 'PENDING',
           received_at = NULL,
           received_by = NULL,
           shipment_ref_type = NULL,
           shipment_ref_id = NULL,
           shipped_at = NULL,
           shipped_by = NULL
     WHERE id = 47452 AND production_order_id = 2667;

    UPDATE production_order_item
       SET warehouse_received_qty = 0, updated_at = now()
     WHERE id = 12883 AND production_order_id = 2667;
END $$;

-- Verificación: venta EN_PRODUCCION, orden IN_PROGRESS, pieza PENDING, tarea PENDING, Bodega PT sin cambio.
SELECT os.sale_number, os.status AS venta, os.dispatched_at, os.shipment_number, os.guide_number,
       po.code, po.status AS orden, i.warehouse_received_qty AS recibido,
       u.receipt_status AS pieza, u.shipped_at,
       (SELECT t.code || ' ' || t.status FROM task t JOIN task_item ti ON ti.task_id = t.id
         WHERE ti.production_order_item_id = i.id ORDER BY t.id DESC LIMIT 1) AS tarea,
       (SELECT pil.quantity FROM product_inventory_location pil
         WHERE pil.id = 14976) AS bodega_pt_tania_negro
  FROM production_order po
  JOIN production_order_item i ON i.production_order_id = po.id
  JOIN online_sale os ON os.id = i.online_sale_id
  LEFT JOIN production_order_warehouse_unit u ON u.production_order_item_id = i.id
 WHERE po.id = 2667;

COMMIT;
