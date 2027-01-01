-- =====================================================================================================================
-- WhatsApp / Remarketing: código ÚNICO por cliente + descuentos programados por fechas
-- Correr ANTES de desplegar el back (después del 01). Se puede correr varias veces.
-- Mientras no se corra, el back sigue como antes (un código por venta) y no hay descuentos programados.
-- =====================================================================================================================
BEGIN;

-- 1) El código es del cliente (su celular), no de la venta: todas sus garantías llevan el mismo.
ALTER TABLE wa_contact ADD COLUMN IF NOT EXISTS customer_code VARCHAR(16);

-- Clientes que ya compraron: se quedan con el código de su PRIMERA venta (el primero que recibieron por WhatsApp).
-- Los códigos de sus otras ventas se siguen reconociendo (wa_warranty.code no se toca).
UPDATE wa_contact c
SET customer_code = f.code
FROM (
    SELECT DISTINCT ON (contact_id) contact_id, code
    FROM wa_warranty
    WHERE code IS NOT NULL AND contact_id IS NOT NULL
    ORDER BY contact_id, id
) f
WHERE f.contact_id = c.id AND c.customer_code IS NULL;

CREATE UNIQUE INDEX IF NOT EXISTS uq_wa_contact_customer_code ON wa_contact (customer_code) WHERE customer_code IS NOT NULL;

-- Varias garantías del mismo cliente comparten código: el índice deja de ser único.
DROP INDEX IF EXISTS uq_wa_warranty_code;
CREATE INDEX IF NOT EXISTS idx_wa_warranty_code ON wa_warranty (code) WHERE code IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_wa_warranty_contact ON wa_warranty (contact_id);

-- 2) Descuentos programados: valen entre dos fechas, para todos los códigos o solo para los clientes elegidos.
CREATE TABLE IF NOT EXISTS wa_code_discount (
    id                    BIGSERIAL PRIMARY KEY,
    name                  VARCHAR(120)  NOT NULL,
    discount_type         VARCHAR(10)   NOT NULL DEFAULT 'PERCENT',   -- PERCENT | AMOUNT
    discount_value        NUMERIC(12,2) NOT NULL,
    starts_on             DATE          NOT NULL,
    ends_on               DATE          NOT NULL,
    min_purchase          NUMERIC(12,2) NOT NULL DEFAULT 0,
    max_uses_per_customer INT           NOT NULL DEFAULT 1,           -- 0 = sin límite
    applies_to            VARCHAR(10)   NOT NULL DEFAULT 'CODES',     -- ALL | CODES
    active                BOOLEAN       NOT NULL DEFAULT TRUE,
    created_by            BIGINT,
    created_at            TIMESTAMP     NOT NULL DEFAULT NOW(),
    updated_at            TIMESTAMP     NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_wa_code_discount_dates ON wa_code_discount (starts_on, ends_on) WHERE active;

CREATE TABLE IF NOT EXISTS wa_code_discount_target (
    discount_id BIGINT NOT NULL REFERENCES wa_code_discount (id) ON DELETE CASCADE,
    contact_id  BIGINT NOT NULL REFERENCES wa_contact (id),
    PRIMARY KEY (discount_id, contact_id)
);
CREATE INDEX IF NOT EXISTS idx_wa_code_discount_target_contact ON wa_code_discount_target (contact_id);

-- El uso del código dice con qué descuento programado se cobró (reason = 'PROG').
ALTER TABLE wa_code_redemption ADD COLUMN IF NOT EXISTS discount_id BIGINT;
CREATE INDEX IF NOT EXISTS idx_wa_code_redemption_discount ON wa_code_redemption (discount_id, contact_id) WHERE discount_id IS NOT NULL;

COMMIT;

-- Verificación: ningún cliente con garantías debe quedar sin código (debe dar 0).
SELECT COUNT(*) AS clientes_sin_codigo
FROM wa_contact c
WHERE c.customer_code IS NULL
  AND EXISTS (SELECT 1 FROM wa_warranty w WHERE w.contact_id = c.id AND w.code IS NOT NULL);
