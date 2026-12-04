-- Costo promedio móvil perpetuo del cuero.
-- PostgreSQL, para DataGrip. No usa meta-comandos de psql.
-- Correr DESPUÉS de migration-costeo-productos.sql y migration-costeo-cuero-cinchos.sql,
-- y ANTES de desplegar el back que lee leather_inventory.avg_cost (ddl-auto=validate).
--
-- No toca product_cost, product_cost_version ni ninguna fila de leather_movement (ni SALIDA ni ENTRADA).
-- El promedio de apertura, por material:
--   1. última ENTRADA con unit_cost > 0 (movement_date DESC, id DESC);
--   2. si no hay, promedio simple de cost_leather_price activos de su tipo (CINCHO si el nombre
--      contiene CINCHO, si no GENERAL);
--   3. si tampoco hay, avg_cost queda NULL (el costeo usa el promedio de lista en ese momento).
--
-- CÓMO APLICARLO
--   1. Ejecute solo el BLOQUE 1. Revise la consulta de verificación.
--   2. Cambie el ROLLBACK del bloque 1 por COMMIT y ejecútelo de nuevo.
--   3. Ejecute el BLOQUE 2 para confirmar lo ya guardado.
-- El archivo termina cada bloque de escritura en ROLLBACK para no aplicar nada si se corre completo.
-- El BLOQUE 3 deshace una migración ya confirmada: cambie su ROLLBACK por COMMIT solo para eso.

-- =============================================================================
-- BLOQUE 1. Migración de revisión. Termina en ROLLBACK.
-- =============================================================================
BEGIN;

SET LOCAL TIME ZONE 'America/Guatemala';

CREATE TABLE IF NOT EXISTS _bak_leather_inventory_20261203 AS
SELECT * FROM leather_inventory;

CREATE TABLE IF NOT EXISTS _bak_material_20261203 AS
SELECT * FROM material;

ALTER TABLE leather_inventory ADD COLUMN IF NOT EXISTS avg_cost NUMERIC(14, 6);
ALTER TABLE leather_inventory ADD COLUMN IF NOT EXISTS avg_cost_updated_at TIMESTAMP;

CREATE TABLE IF NOT EXISTS leather_cost_history (
    id               BIGSERIAL PRIMARY KEY,
    material_id      BIGINT         NOT NULL,
    movement_id      BIGINT,
    qty_before       NUMERIC(14, 3),
    avg_before       NUMERIC(14, 6),
    qty_in           NUMERIC(14, 3),
    landed_unit_cost NUMERIC(14, 6),
    qty_after        NUMERIC(14, 3),
    avg_after        NUMERIC(14, 6),
    source           VARCHAR(20)    NOT NULL,
    created_at       TIMESTAMP      NOT NULL DEFAULT localtimestamp,
    CONSTRAINT uq_leather_cost_history_movement UNIQUE (movement_id),
    CONSTRAINT fk_leather_cost_history_movement FOREIGN KEY (movement_id) REFERENCES leather_movement (id),
    CONSTRAINT chk_leather_cost_history_source CHECK (source IN ('SEED', 'RECEPTION', 'DELIVERY_CANCEL'))
);

CREATE INDEX IF NOT EXISTS idx_leather_cost_history_material_created
    ON leather_cost_history (material_id, created_at);

WITH last_entrada AS (
    SELECT DISTINCT ON (material_id)
           material_id,
           unit_cost
    FROM leather_movement
    WHERE movement_type = 'ENTRADA'
      AND unit_cost IS NOT NULL
      AND unit_cost > 0
    ORDER BY material_id, movement_date DESC, id DESC
),
list_avg AS (
    SELECT leather_type, AVG(price_per_sqft) AS price
    FROM cost_leather_price
    WHERE active
    GROUP BY leather_type
),
chosen AS (
    SELECT li.material_id,
           CASE WHEN le.unit_cost IS NOT NULL THEN le.unit_cost ELSE la.price END AS avg_cost
    FROM leather_inventory li
    JOIN material m ON m.id = li.material_id
    LEFT JOIN last_entrada le ON le.material_id = li.material_id
    LEFT JOIN list_avg la
           ON la.leather_type = CASE WHEN UPPER(m.name) LIKE '%CINCHO%' THEN 'CINCHO' ELSE 'GENERAL' END
)
UPDATE leather_inventory li
SET avg_cost = ROUND(c.avg_cost, 6),
    avg_cost_updated_at = localtimestamp
FROM chosen c
WHERE li.material_id = c.material_id
  AND li.avg_cost IS NULL
  AND c.avg_cost IS NOT NULL;

INSERT INTO leather_cost_history (
    material_id, movement_id, qty_before, avg_before, qty_in, landed_unit_cost,
    qty_after, avg_after, source, created_at)
SELECT li.material_id,
       NULL,
       li.quantity_available,
       NULL,
       0,
       li.avg_cost,
       li.quantity_available,
       li.avg_cost,
       'SEED',
       localtimestamp
FROM leather_inventory li
WHERE li.avg_cost IS NOT NULL
  AND NOT EXISTS (
      SELECT 1
      FROM leather_cost_history h
      WHERE h.material_id = li.material_id
        AND h.source = 'SEED'
  );

-- El costo del material sigue al promedio móvil (escala 4 de material.unit_cost).
-- No se toca un cuero cuyo promedio quedó NULL.
UPDATE material m
SET unit_cost = ROUND(li.avg_cost, 4),
    purchase_price = CASE
        WHEN m.purchase_quantity IS NOT NULL AND m.purchase_quantity > 0
            THEN ROUND(li.avg_cost * m.purchase_quantity, 2)
        ELSE m.purchase_price
    END
FROM leather_inventory li
WHERE m.id = li.material_id
  AND li.avg_cost IS NOT NULL;

-- Verificación dentro de la transacción (se ve antes del ROLLBACK).
WITH last_entrada AS (
    SELECT DISTINCT ON (material_id)
           material_id,
           unit_cost
    FROM leather_movement
    WHERE movement_type = 'ENTRADA'
      AND unit_cost IS NOT NULL
      AND unit_cost > 0
    ORDER BY material_id, movement_date DESC, id DESC
),
list_avg AS (
    SELECT leather_type, AVG(price_per_sqft) AS price
    FROM cost_leather_price
    WHERE active
    GROUP BY leather_type
)
SELECT m.id AS material_id,
       m.sku,
       m.name,
       li.quantity_available,
       li.avg_cost,
       CASE
           WHEN le.unit_cost IS NOT NULL THEN 'LAST_ENTRADA'
           WHEN la.price IS NOT NULL THEN 'LIST_AVG'
           ELSE 'NONE'
       END AS seed_source
FROM leather_inventory li
JOIN material m ON m.id = li.material_id
LEFT JOIN last_entrada le ON le.material_id = li.material_id
LEFT JOIN list_avg la
       ON la.leather_type = CASE WHEN UPPER(m.name) LIKE '%CINCHO%' THEN 'CINCHO' ELSE 'GENERAL' END
ORDER BY m.name, m.sku;

ROLLBACK;

-- =============================================================================
-- BLOQUE 2. Verificación DESPUÉS de cambiar el ROLLBACK del bloque 1 por COMMIT.
-- Lista existencia, promedio y de dónde salió la semilla.
-- =============================================================================
WITH last_entrada AS (
    SELECT DISTINCT ON (material_id)
           material_id,
           unit_cost
    FROM leather_movement
    WHERE movement_type = 'ENTRADA'
      AND unit_cost IS NOT NULL
      AND unit_cost > 0
    ORDER BY material_id, movement_date DESC, id DESC
),
list_avg AS (
    SELECT leather_type, AVG(price_per_sqft) AS price
    FROM cost_leather_price
    WHERE active
    GROUP BY leather_type
)
SELECT m.id AS material_id,
       m.sku,
       m.name,
       li.quantity_available,
       li.avg_cost,
       CASE
           WHEN le.unit_cost IS NOT NULL THEN 'LAST_ENTRADA'
           WHEN la.price IS NOT NULL THEN 'LIST_AVG'
           ELSE 'NONE'
       END AS seed_source
FROM leather_inventory li
JOIN material m ON m.id = li.material_id
LEFT JOIN last_entrada le ON le.material_id = li.material_id
LEFT JOIN list_avg la
       ON la.leather_type = CASE WHEN UPPER(m.name) LIKE '%CINCHO%' THEN 'CINCHO' ELSE 'GENERAL' END
ORDER BY m.name, m.sku;

-- =============================================================================
-- BLOQUE 3. Reverso de una migración YA CONFIRMADA. Termina en ROLLBACK.
-- Para deshacerla de verdad, cambie el ROLLBACK por COMMIT y ejecute solo este bloque.
-- No borra las tablas de respaldo.
-- =============================================================================
BEGIN;

UPDATE material m
SET unit_cost = b.unit_cost,
    purchase_price = b.purchase_price,
    updated_at = b.updated_at,
    updated_by = b.updated_by
FROM _bak_material_20261203 b
WHERE m.id = b.id;

DROP TABLE IF EXISTS leather_cost_history;

ALTER TABLE leather_inventory DROP COLUMN IF EXISTS avg_cost;
ALTER TABLE leather_inventory DROP COLUMN IF EXISTS avg_cost_updated_at;

ROLLBACK;
