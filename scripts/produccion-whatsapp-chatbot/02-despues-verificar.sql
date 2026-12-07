-- =====================================================================================================
-- WhatsApp y chatbot: verificación después de correr 01 (solo lectura, no cambia nada).
-- Resultado esperado:
--   tablas_wa = 9, permisos = 2, roles_admin_con_permisos >= 1, modo_envio = OFF (o el que ya se haya puesto).
-- =====================================================================================================

SELECT
    (SELECT count(*)
       FROM information_schema.tables
      WHERE table_schema = current_schema()
        AND table_name IN ('wa_setting', 'wa_contact', 'wa_campaign', 'wa_message',
                           'wa_warranty', 'wa_cross_sell_rule', 'wa_info_topic', 'wa_product_photo', 'wa_order'))            AS tablas_wa,
    (SELECT count(*)
       FROM permission
      WHERE code IN ('MARKETING.WHATSAPP.VER', 'MARKETING.WHATSAPP.EDITAR'))                AS permisos,
    (SELECT count(DISTINCT rp.role_id)
       FROM role_permission rp
       JOIN permission p ON p.id = rp.permission_id
      WHERE p.code = 'MARKETING.WHATSAPP.EDITAR')                                          AS roles_admin_con_permisos,
    (SELECT setting_value FROM wa_setting WHERE setting_key = 'WA_SEND_MODE')              AS modo_envio;

-- Roles que ven el menú Marketing > WhatsApp y Chatbot:
SELECT r.name AS rol, p.code AS permiso
  FROM role_permission rp
  JOIN role r       ON r.id = rp.role_id
  JOIN permission p ON p.id = rp.permission_id
 WHERE p.code LIKE 'MARKETING.WHATSAPP.%'
 ORDER BY r.name, p.code;
