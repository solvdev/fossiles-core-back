-- Historial de ventas subido por Excel (meses que el sistema no tiene, p. ej. enero 2026) para sugerir la
-- orden de producción del mismo mes del año siguiente. Un lote por mes: volver a subir el mes lo reemplaza.
-- Idempotente. Correr ANTES de desplegar el back.

CREATE TABLE IF NOT EXISTS sales_history_batch (
    id            BIGSERIAL PRIMARY KEY,
    period_year   INT          NOT NULL,
    period_month  INT          NOT NULL CHECK (period_month BETWEEN 1 AND 12),
    file_name     VARCHAR(255),
    line_count    INT          NOT NULL DEFAULT 0,
    total_units   INT          NOT NULL DEFAULT 0,
    created_at    TIMESTAMP    NOT NULL DEFAULT NOW(),
    created_by    BIGINT,
    CONSTRAINT uq_sales_history_batch_period UNIQUE (period_year, period_month)
);

CREATE TABLE IF NOT EXISTS sales_history_line (
    id          BIGSERIAL PRIMARY KEY,
    batch_id    BIGINT      NOT NULL REFERENCES sales_history_batch (id) ON DELETE CASCADE,
    product_id  BIGINT      NOT NULL,
    color_id    BIGINT,
    size_key    VARCHAR(20) NOT NULL DEFAULT '',
    quantity    INT         NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_sales_history_line_batch ON sales_history_line (batch_id);
