-- Kardex con costos: índices para las consultas por producto, ubicación y material.
-- Correr ANTES de desplegar el back (el back funciona sin ellos, pero lento: hoy el kardex de producto y el de
-- materiales no tienen índice por producto/ubicación/material y cada consulta recorre la tabla completa).
-- Idempotente: se puede correr varias veces.

CREATE INDEX IF NOT EXISTS idx_pik_product_location_date
    ON product_inventory_kardex (product_id, location_id, movement_date, id);

CREATE INDEX IF NOT EXISTS idx_pik_location_date
    ON product_inventory_kardex (location_id, movement_date, id);

CREATE INDEX IF NOT EXISTS idx_mik_material_date
    ON material_inventory_kardex (material_id, movement_date, id);

CREATE INDEX IF NOT EXISTS idx_mik_movement_type
    ON material_inventory_kardex (movement_type);

CREATE INDEX IF NOT EXISTS idx_pik_hist_product_location
    ON product_inventory_kardex_historico (product_id, location_id, movement_date);

ANALYZE product_inventory_kardex;
ANALYZE material_inventory_kardex;
ANALYZE product_inventory_kardex_historico;
