-- Fotos por color: qué lado muestra cada foto (frente, atrás, de lado, por dentro, detalle, en uso).
-- Se puede correr antes o después del back y las veces que sea. Sin esto las fotos funcionan igual, pero no se pueden
-- marcar por lado.
ALTER TABLE wa_product_photo ADD COLUMN IF NOT EXISTS side VARCHAR(20);

-- Revisión: debe dar 1.
SELECT COUNT(*) AS columna_lista FROM information_schema.columns WHERE table_name = 'wa_product_photo' AND column_name = 'side';
