-- Reglas de remarketing para la PROMOCION NAVIDEÑA 2026 (8 al 31 de diciembre, todos los kioscos:
-- al llevar 2 artículos, el de menor precio tiene 20 % de descuento).
--
-- Correr DESPUÉS de que Meta apruebe la plantilla `oferta_navidad` (4 variables: nombre, lo que compró,
-- lo que se le ofrece, vigencia). Si se corre antes, las ofertas quedan FALLIDAS por plantilla inexistente.
--
-- Van con prioridad 1-4, así ganan sobre las reglas normales (10-40) mientras estén activas.
-- La oferta sale 2 días después de la compra, para que llegue antes del 31.
-- Se puede correr más de una vez: no duplica.

BEGIN;

INSERT INTO wa_cross_sell_rule (name, source_category_id, source_audience, target_category_id, delay_days, delay_unit,
                                offer_text, template_name, active, priority, created_at, updated_at)
SELECT v.name, src.id, v.audience, dst.id, 2, 'DIAS',
       'Vale hasta el 31 de diciembre en todos los kioscos Fossiles.', 'oferta_navidad', TRUE, v.priority, NOW(), NOW()
FROM (VALUES
    ('Navidad: billetera → cincho (dama)',      'BILLETERAS PARA CABALLERO Y DAMA', 'CINCHOS', 'DAMA', 1),
    ('Navidad: billetera → cincho (caballero)', 'BILLETERAS PARA CABALLERO Y DAMA', 'CINCHOS', 'CABALLERO', 2),
    ('Navidad: cincho → billetera (dama)',      'CINCHOS', 'BILLETERAS PARA CABALLERO Y DAMA', 'DAMA', 3),
    ('Navidad: cincho → billetera (caballero)', 'CINCHOS', 'BILLETERAS PARA CABALLERO Y DAMA', 'CABALLERO', 4)
) AS v(name, source_category, target_category, audience, priority)
JOIN product_category src ON UPPER(src.name) = v.source_category
JOIN product_category dst ON UPPER(dst.name) = v.target_category
WHERE NOT EXISTS (SELECT 1 FROM wa_cross_sell_rule r WHERE r.name = v.name);

SELECT priority, name, source_audience, delay_days, delay_unit, template_name, active
FROM wa_cross_sell_rule ORDER BY priority, id;

COMMIT;

-- EL 29 DE DICIEMBRE: apagarlas, para que ninguna oferta llegue después de que termine la promoción.
-- (También se puede desde Marketing > WhatsApp > Kioscos.)
--
-- UPDATE wa_cross_sell_rule SET active = FALSE, updated_at = NOW() WHERE name LIKE 'Navidad:%';
-- UPDATE wa_message SET status = 'CANCELADO', error = 'Promoción navideña terminada'
--  WHERE purpose = 'REMARKETING' AND status = 'EN_COLA' AND template_name = 'oferta_navidad';
