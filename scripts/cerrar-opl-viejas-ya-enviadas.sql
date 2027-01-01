-- Ventas en línea que YA se enviaron pero cuya producción quedó abierta en el sistema.
--
-- Bodega las surtió de stock o las despachó sin pasar por recepción, así que quedaron:
--   · tareas PENDING / IN_PROGRESS (nunca se produjeron: se surtió de stock)
--   · tareas AWAITING_WAREHOUSE (producidas, bodega nunca las recibió en el sistema)
--   · órdenes OPL en IN_PROGRESS / PENDING con todas sus ventas ya enviadas
--
-- Este script las da por terminadas:
--   · tarea -> COMPLETED. Las que nunca se produjeron quedan SIN comisión y con nota «surtida de stock».
--   · orden -> COMPLETED cuando todas sus ventas están enviadas y no le queda tarea abierta.
--
-- Solo toca tareas cuyas líneas son TODAS de ventas en línea ya enviadas (ENVIADO / ENTREGADO).
-- Una tarea que además lleva piezas de otra orden sin enviar NO se toca (se lista al final).
-- NO toca existencias, kardex, ventas ni piezas de bodega.
-- NO toca la OPL-1772 (venta #185): esa sí se va a producir (regresar-a-produccion-opl-1772-venta-185.sql).
--
-- Respaldo: bk_cerrar_opl_enviadas_20261222_task y bk_cerrar_opl_enviadas_20261222_po.
-- Idempotente: al volver a correrlo ya no encuentra nada que cerrar.

BEGIN;

CREATE TEMP TABLE _tareas_a_cerrar ON COMMIT DROP AS
SELECT t.id, t.status AS estado_anterior,
       (SELECT max(os.dispatched_at)
          FROM task_item ti
          JOIN production_order_item i ON i.id = ti.production_order_item_id
          JOIN online_sale os ON os.id = i.online_sale_id
         WHERE ti.task_id = t.id) AS enviado_el
  FROM task t
 WHERE t.status IN ('PENDING', 'IN_PROGRESS', 'AWAITING_WAREHOUSE')
   AND EXISTS (SELECT 1 FROM task_item ti WHERE ti.task_id = t.id)
   AND NOT EXISTS (
        SELECT 1
          FROM task_item ti
          LEFT JOIN production_order_item i ON i.id = ti.production_order_item_id
          LEFT JOIN production_order po ON po.id = i.production_order_id
          LEFT JOIN online_sale os ON os.id = i.online_sale_id
         WHERE ti.task_id = t.id
           AND (i.id IS NULL
                OR i.id = 12883                               -- OPL-1772: se va a producir
                OR po.order_type IS DISTINCT FROM 'VENTA_EN_LINEA'
                OR os.id IS NULL
                OR os.status NOT IN ('ENVIADO', 'ENTREGADO')));

CREATE TABLE IF NOT EXISTS bk_cerrar_opl_enviadas_20261222_task AS
SELECT t.* FROM task t WHERE false;
INSERT INTO bk_cerrar_opl_enviadas_20261222_task
SELECT t.* FROM task t JOIN _tareas_a_cerrar c ON c.id = t.id;

UPDATE task t
   SET status = 'COMPLETED',
       completed_at = coalesce(t.completed_at, c.enviado_el, now()),
       commission_eligible = CASE WHEN c.estado_anterior = 'AWAITING_WAREHOUSE'
                                  THEN t.commission_eligible ELSE false END,
       observations = CASE WHEN c.estado_anterior = 'AWAITING_WAREHOUSE' THEN t.observations
                           ELSE left(btrim(coalesce(t.observations, '')
                                || CASE WHEN coalesce(btrim(t.observations), '') = '' THEN '' ELSE ' | ' END
                                || 'Cerrada sin producir: la venta se surtió de stock y ya se envió'), 500) END,
       updated_at = now()
  FROM _tareas_a_cerrar c
 WHERE c.id = t.id;

CREATE TEMP TABLE _ordenes_a_cerrar ON COMMIT DROP AS
SELECT po.id
  FROM production_order po
 WHERE po.order_type = 'VENTA_EN_LINEA'
   AND po.status IN ('PENDING', 'IN_PROGRESS')
   AND po.id <> 2667
   AND EXISTS (SELECT 1 FROM production_order_item i
                WHERE i.production_order_id = po.id AND i.online_sale_id IS NOT NULL)
   AND NOT EXISTS (
        SELECT 1 FROM production_order_item i
          LEFT JOIN online_sale os ON os.id = i.online_sale_id
         WHERE i.production_order_id = po.id
           AND (os.id IS NULL OR os.status NOT IN ('ENVIADO', 'ENTREGADO')))
   AND NOT EXISTS (
        SELECT 1 FROM production_order_item i
          JOIN task_item ti ON ti.production_order_item_id = i.id
          JOIN task t ON t.id = ti.task_id
         WHERE i.production_order_id = po.id
           AND t.status NOT IN ('COMPLETED', 'CANCELLED'))
   AND NOT EXISTS (
        SELECT 1 FROM task t
         WHERE t.production_order_id = po.id
           AND t.status NOT IN ('COMPLETED', 'CANCELLED'));

CREATE TABLE IF NOT EXISTS bk_cerrar_opl_enviadas_20261222_po AS
SELECT po.* FROM production_order po WHERE false;
INSERT INTO bk_cerrar_opl_enviadas_20261222_po
SELECT po.* FROM production_order po JOIN _ordenes_a_cerrar c ON c.id = po.id;

UPDATE production_order po
   SET status = 'COMPLETED', updated_at = now()
  FROM _ordenes_a_cerrar c
 WHERE c.id = po.id;

-- Resumen de lo que se cerró en esta corrida.
SELECT 'tareas cerradas (' || estado_anterior || ')' AS que, count(*) AS cuantas
  FROM _tareas_a_cerrar GROUP BY estado_anterior
UNION ALL
SELECT 'órdenes OPL cerradas', count(*) FROM _ordenes_a_cerrar
ORDER BY 1;

-- Lo que NO se cerró: tareas abiertas que mezclan una venta ya enviada con piezas todavía sin enviar.
SELECT t.code AS tarea, t.status, t.scheduled_date,
       string_agg(DISTINCT coalesce(po.code, '?') || ' venta ' || coalesce(os.sale_number, '-')
                  || ' ' || coalesce(os.status, 'sin venta'), ' · ') AS lineas
  FROM task t
  JOIN task_item ti ON ti.task_id = t.id
  LEFT JOIN production_order_item i ON i.id = ti.production_order_item_id
  LEFT JOIN production_order po ON po.id = i.production_order_id
  LEFT JOIN online_sale os ON os.id = i.online_sale_id
 WHERE t.status IN ('PENDING', 'IN_PROGRESS', 'AWAITING_WAREHOUSE')
   AND EXISTS (SELECT 1 FROM task_item ti2
                 JOIN production_order_item i2 ON i2.id = ti2.production_order_item_id
                 JOIN production_order po2 ON po2.id = i2.production_order_id
                 JOIN online_sale os2 ON os2.id = i2.online_sale_id
                WHERE ti2.task_id = t.id AND po2.order_type = 'VENTA_EN_LINEA'
                  AND os2.status IN ('ENVIADO', 'ENTREGADO') AND i2.id <> 12883)
 GROUP BY t.id, t.code, t.status, t.scheduled_date
 ORDER BY t.id;

COMMIT;
