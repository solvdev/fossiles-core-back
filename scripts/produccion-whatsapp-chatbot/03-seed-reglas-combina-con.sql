-- Reglas «combina con» de arranque: billetera ↔ cincho, para dama y para caballero.
-- Correr DESPUÉS del script 01 (necesita source_audience y target_category_id). Se puede correr varias veces:
-- no duplica (compara por nombre) y no toca las reglas que ya existan.
--
-- Cada regla ofrece «lo más vendido» de la categoría destino que combine con lo que compró, y sale el próximo
-- 15 o 30 del mes (días de pago) con al menos 3 días desde la compra.
-- El texto va después de «🎁 Solo para ti:» en el mensaje. No lleva porcentaje a propósito: el descuento solo existe
-- con el código único del cliente (lo cobra la encargada en el kiosco), y el sistema agrega solo al final
-- «presenta tu código FOS-XXXX en el kiosco y la encargada te aplica N % de descuento» cuando el descuento por
-- código está encendido (Marketing > WhatsApp > Kioscos > Código de cliente).

INSERT INTO wa_cross_sell_rule (name, source_category_id, source_audience, target_category_id, delay_days, delay_unit,
                                offer_text, active, priority, created_at, updated_at)
SELECT v.name, src.id, v.audience, dst.id, 3, 'QUINCENA', v.offer_text, TRUE, v.priority, NOW(), NOW()
FROM (VALUES
    ('Billetera → cincho (dama)', 'BILLETERAS PARA CABALLERO Y DAMA', 'CINCHOS', 'DAMA', 10,
     'El cincho que hace juego con tu billetera 💛'),
    ('Billetera → cincho (caballero)', 'BILLETERAS PARA CABALLERO Y DAMA', 'CINCHOS', 'CABALLERO', 20,
     'Tu cincho de cuero, el complemento ideal de tu billetera'),
    ('Cincho → billetera (dama)', 'CINCHOS', 'BILLETERAS PARA CABALLERO Y DAMA', 'DAMA', 30,
     'La billetera que combina con tu cincho 💛'),
    ('Cincho → billetera (caballero)', 'CINCHOS', 'BILLETERAS PARA CABALLERO Y DAMA', 'CABALLERO', 40,
     'Tu billetera de cuero, a juego con tu cincho')
) AS v(name, source_category, target_category, audience, priority, offer_text)
JOIN product_category src ON UPPER(src.name) = v.source_category
JOIN product_category dst ON UPPER(dst.name) = v.target_category
WHERE NOT EXISTS (SELECT 1 FROM wa_cross_sell_rule r WHERE r.name = v.name);

-- Verificación: deben salir las 4 reglas con su categoría de origen y de destino.
SELECT r.priority, r.name, sc.name AS si_compro, r.source_audience AS para_quien, tc.name AS ofrecer, r.delay_unit, r.offer_text
FROM wa_cross_sell_rule r
LEFT JOIN product_category sc ON sc.id = r.source_category_id
LEFT JOIN product_category tc ON tc.id = r.target_category_id
ORDER BY r.priority, r.id;
