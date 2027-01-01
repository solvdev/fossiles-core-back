-- Costeo: el cuero de cinchos se cuesta aparte del de bolsas (otro proveedor, otro cuero). Idempotente.
-- Correr DESPUÉS de migration-costeo-productos.sql y ANTES de desplegar el back.
--  * cost_leather_price.leather_type: GENERAL (bolsas y demás) o CINCHO. Los precios ya capturados quedan GENERAL.
--  * product_cost_version.leather_price_cinchos: precio de cincho con que se guardó cada versión.
-- Mientras no se capture un proveedor de cincho, los cinchos siguen usando el precio general.

ALTER TABLE cost_leather_price
    ADD COLUMN IF NOT EXISTS leather_type VARCHAR(10) NOT NULL DEFAULT 'GENERAL';

ALTER TABLE cost_leather_price DROP CONSTRAINT IF EXISTS chk_cost_leather_price_type;
ALTER TABLE cost_leather_price
    ADD CONSTRAINT chk_cost_leather_price_type CHECK (leather_type IN ('GENERAL', 'CINCHO'));

ALTER TABLE product_cost_version ADD COLUMN IF NOT EXISTS leather_price_cinchos NUMERIC(12, 4);

-- Las versiones anteriores se calcularon con un solo precio para todo.
UPDATE product_cost_version SET leather_price_cinchos = leather_price WHERE leather_price_cinchos IS NULL;
