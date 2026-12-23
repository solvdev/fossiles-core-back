-- 07 · Reclamos de garantía (POS > Garantías > «Registrar reclamo»).
-- Correr ANTES de desplegar el back que lo usa. Si no se corre, Garantías sigue igual: solo no aparece el botón.
-- Se puede correr más de una vez.

CREATE TABLE IF NOT EXISTS wa_warranty_claim (
    id                BIGSERIAL PRIMARY KEY,
    warranty_id       BIGINT       NOT NULL REFERENCES wa_warranty (id),
    outcome           VARCHAR(20)  NOT NULL CHECK (outcome IN ('ACEPTADA', 'RECHAZADA')),
    reason            VARCHAR(500) NOT NULL,
    product_name      VARCHAR(250),
    kiosk_location_id BIGINT,
    kiosk_name        VARCHAR(200),
    created_by        BIGINT,
    created_by_name   VARCHAR(200),
    created_at        TIMESTAMP    NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_wa_warranty_claim_warranty ON wa_warranty_claim (warranty_id);

COMMENT ON TABLE wa_warranty_claim IS 'Reclamos de garantía atendidos en kiosco: quién, dónde, por qué y si se aceptó.';

-- Verificación: debe devolver 1.
SELECT COUNT(*) AS tabla_wa_warranty_claim
FROM information_schema.tables
WHERE table_name = 'wa_warranty_claim';
