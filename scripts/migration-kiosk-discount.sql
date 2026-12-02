-- Descuentos a encargadas de kiosco (Contabilidad > Calendario > Descuentos).
-- Los escribe contabilidad a mano (por los cruces de mercadería el sistema no los calcula).
-- Correr ANTES de desplegar el back de feature/descuentos-conteo. Se puede correr dos veces.
BEGIN;

CREATE TABLE IF NOT EXISTS kiosk_discount (
    id            BIGSERIAL PRIMARY KEY,
    charge_year   INTEGER        NOT NULL,
    charge_month  INTEGER        NOT NULL CHECK (charge_month BETWEEN 1 AND 12),
    charge_half   INTEGER        NOT NULL CHECK (charge_half IN (1, 2)),
    location_id   BIGINT         REFERENCES locations (id),
    kiosk_name    VARCHAR(120)   NOT NULL,
    role          VARCHAR(60),
    person_name   VARCHAR(150)   NOT NULL,
    concept       VARCHAR(200)   NOT NULL,
    description   VARCHAR(300),
    units         NUMERIC(10, 2),
    unit_price    NUMERIC(12, 2),
    total         NUMERIC(12, 2) NOT NULL,
    observations  TEXT,
    count_id      BIGINT         REFERENCES kiosco_physical_count (id) ON DELETE SET NULL,
    created_by    BIGINT         NOT NULL,
    created_at    TIMESTAMP      NOT NULL DEFAULT NOW(),
    updated_by    BIGINT,
    updated_at    TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_kiosk_discount_quincena ON kiosk_discount (charge_year, charge_month, charge_half, id);

COMMIT;
