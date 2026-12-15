-- Pago MIXTO del POS con hasta 4 tarjetas: columnas de las tarjetas 3 y 4.
-- Correr ANTES de desplegar el back (la entidad ya las mapea).
-- En MIXTO card_amount sigue siendo el TOTAL de tarjeta; card2/3/4 guardan el desglose
-- y el monto de la tarjeta 1 es card_amount menos las demás.
ALTER TABLE kiosk_sale
    ADD COLUMN IF NOT EXISTS card3_amount DECIMAL(12, 2),
    ADD COLUMN IF NOT EXISTS card3_auth_number VARCHAR(40),
    ADD COLUMN IF NOT EXISTS card3_last4 VARCHAR(4),
    ADD COLUMN IF NOT EXISTS card3_brand VARCHAR(10),
    ADD COLUMN IF NOT EXISTS card3_voucher_amount DECIMAL(12, 2),
    ADD COLUMN IF NOT EXISTS card4_amount DECIMAL(12, 2),
    ADD COLUMN IF NOT EXISTS card4_auth_number VARCHAR(40),
    ADD COLUMN IF NOT EXISTS card4_last4 VARCHAR(4),
    ADD COLUMN IF NOT EXISTS card4_brand VARCHAR(10),
    ADD COLUMN IF NOT EXISTS card4_voucher_amount DECIMAL(12, 2);
