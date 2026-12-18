-- Control de Cuero (rediseño): índices para las lecturas agregadas de /api/leather/control.
-- Idempotente. Correr ANTES de desplegar el back (el back funciona sin ellos, pero más lento).
--
--   docker exec -i fossiles-pg-local psql -U fossilesadmin -d fossilesgt < scripts/migration-control-cuero-indices.sql

-- Kardex y resumen por cuero: material + fecha (y orden estable por id).
CREATE INDEX IF NOT EXISTS idx_leather_mov_material_date
    ON leather_movement (material_id, movement_date, id);

-- Entregas por OP (órdenes que esperan cuero, reversas, consumos por orden).
CREATE INDEX IF NOT EXISTS idx_leather_mov_production_order
    ON leather_movement (production_order_id)
    WHERE production_order_id IS NOT NULL;

-- Tareas por OP: no existía y lo usan el modal de entrega y varias pantallas de producción.
CREATE INDEX IF NOT EXISTS idx_task_production_order
    ON task (production_order_id);

ANALYZE leather_movement;
ANALYZE task;
