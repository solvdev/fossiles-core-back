-- 06 · Año de nacimiento del cliente (para llevar registro de edades).
-- Correr ANTES de desplegar el back que lo usa. Si no se corre, el sistema sigue funcionando: solo no guarda el año.
-- Se puede correr más de una vez.

ALTER TABLE wa_contact ADD COLUMN IF NOT EXISTS birth_year SMALLINT;

COMMENT ON COLUMN wa_contact.birth_year IS 'Año de nacimiento (opcional). Con birth_day y birth_month da la edad del cliente.';

-- Verificación: debe devolver 1.
SELECT COUNT(*) AS columna_birth_year
FROM information_schema.columns
WHERE table_name = 'wa_contact' AND column_name = 'birth_year';
