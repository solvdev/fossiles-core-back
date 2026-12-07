-- Contabilidad > Descuentos: «Ocurrió un error interno» al agregar un descuento.
-- La tabla kiosk_discount se creó con la primera versión de migration-kiosk-discount.sql, que no tenía employee_id;
-- CREATE TABLE IF NOT EXISTS no agrega columnas a una tabla que ya existe.
-- No necesita desplegar ni reiniciar el back. Se puede correr dos veces.
BEGIN;

ALTER TABLE kiosk_discount ADD COLUMN IF NOT EXISTS employee_id BIGINT REFERENCES employee (id);

COMMIT;

-- Comprobación: debe devolver una fila.
SELECT column_name, data_type
FROM information_schema.columns
WHERE table_name = 'kiosk_discount' AND column_name = 'employee_id';
