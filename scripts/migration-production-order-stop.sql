-- Parar una orden de producción y dejar solo un remanente: lo que se para se quita de la línea y se guarda aquí
-- para poder reanudarlo después. Cada movimiento (PARAR o REANUDAR) queda con motivo, usuario y detalle.
-- Idempotente. Correr ANTES de desplegar el back.

CREATE TABLE IF NOT EXISTS production_order_stop (
    id                   BIGSERIAL PRIMARY KEY,
    production_order_id  BIGINT       NOT NULL,
    kind                 VARCHAR(10)  NOT NULL CHECK (kind IN ('STOP', 'RESUME')),
    reason               VARCHAR(500) NOT NULL,
    detail               TEXT,
    total_units          INT          NOT NULL DEFAULT 0,
    created_at           TIMESTAMP    NOT NULL DEFAULT NOW(),
    created_by           BIGINT
);

CREATE INDEX IF NOT EXISTS idx_production_order_stop_order ON production_order_stop (production_order_id);

-- Lo parado por línea. stopped_sizes y resumed_sizes son JSON {"talla": cantidad}; la talla '' es «sin talla».
-- Lo que sigue parado = stopped_quantity - resumed_quantity.
CREATE TABLE IF NOT EXISTS production_order_stop_line (
    id                        BIGSERIAL PRIMARY KEY,
    stop_id                   BIGINT NOT NULL REFERENCES production_order_stop (id) ON DELETE CASCADE,
    production_order_id       BIGINT NOT NULL,
    production_order_item_id  BIGINT NOT NULL,
    quantity_before           INT    NOT NULL,
    stopped_quantity          INT    NOT NULL,
    stopped_sizes             TEXT   NOT NULL,
    resumed_quantity          INT    NOT NULL DEFAULT 0,
    resumed_sizes             TEXT
);

CREATE INDEX IF NOT EXISTS idx_production_order_stop_line_order ON production_order_stop_line (production_order_id);
CREATE INDEX IF NOT EXISTS idx_production_order_stop_line_item ON production_order_stop_line (production_order_item_id);
