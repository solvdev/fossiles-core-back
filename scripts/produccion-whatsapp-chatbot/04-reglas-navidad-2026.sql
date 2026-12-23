-- Reglas de remarketing para la PROMOCION NAVIDEÑA 2026 (8 al 31 de diciembre, todos los kioscos:
-- al llevar 2 artículos, el de menor precio tiene 20 % de descuento).
--
-- Correr DESPUÉS de que Meta apruebe la plantilla `oferta_navidad` (4 variables: nombre, lo que compró,
-- lo que se le ofrece, vigencia). Si se corre antes, las ofertas quedan FALLIDAS por plantilla inexistente.
--
-- Son generales, como la promoción: aplican a cualquier compra y a cualquier público (el sistema elige
-- para dama, caballero o niño según lo que se llevó el cliente).
--   1. Compró un cincho      → se le sugiere una billetera.
--   2. Compró cualquier cosa → se le sugiere un cincho.
-- Van con prioridad 1-2, así ganan sobre las reglas normales (10-40) mientras estén activas.
-- La oferta sale 1 hora después de cada compra, mientras dure la promoción.
-- Se puede correr más de una vez: no duplica.

BEGIN;

INSERT INTO wa_cross_sell_rule (name, source_category_id, source_audience, target_category_id, delay_days, delay_unit,
                                offer_text, template_name, active, priority, created_at, updated_at)
SELECT v.name, src.id, NULL, dst.id, 1, 'HORAS',
       'Vale hasta el 31 de diciembre en todos los kioscos Fossiles.', 'oferta_navidad', TRUE, v.priority, NOW(), NOW()
FROM (VALUES
    ('Navidad: compró cincho → billetera',        'CINCHOS', 'BILLETERAS PARA CABALLERO Y DAMA', 1),
    ('Navidad: cualquier compra → cincho',        NULL,      'CINCHOS', 2)
) AS v(name, source_category, target_category, priority)
LEFT JOIN product_category src ON UPPER(src.name) = v.source_category
JOIN product_category dst ON UPPER(dst.name) = v.target_category
WHERE (v.source_category IS NULL OR src.id IS NOT NULL)
  AND NOT EXISTS (SELECT 1 FROM wa_cross_sell_rule r WHERE r.name = v.name);

SELECT priority, name, source_audience, delay_days, delay_unit, template_name, active
FROM wa_cross_sell_rule ORDER BY priority, id;

COMMIT;

-- EL 31 DE DICIEMBRE AL CERRAR: apagarlas, para que ninguna oferta llegue después de que termine la promoción.
-- (También se puede desde Marketing > WhatsApp > Kioscos.)
--
-- UPDATE wa_cross_sell_rule SET active = FALSE, updated_at = NOW() WHERE name LIKE 'Navidad:%';
-- UPDATE wa_message SET status = 'CANCELADO', error = 'Promoción navideña terminada'
--  WHERE purpose = 'REMARKETING' AND status = 'EN_COLA' AND template_name = 'oferta_navidad';
