-- 10 · Respuestas rápidas (/nombre) y venta desde Conversaciones.
-- Correr ANTES de desplegar el back que lo usa. Si no se corre, el chat sigue igual: solo avisa que falta al guardar una
-- respuesta rápida o una venta. Se puede correr más de una vez.
BEGIN;

-- 1) Respuestas rápidas del equipo: en el chat se escribe /nombre y sale el mensaje.
CREATE TABLE IF NOT EXISTS wa_quick_reply (
    id         BIGSERIAL PRIMARY KEY,
    shortcut   VARCHAR(30) NOT NULL,                 -- sin la diagonal, en minúsculas
    body       TEXT        NOT NULL,                 -- acepta {nombre} y {codigo}
    created_by BIGINT,
    updated_by BIGINT,
    created_at TIMESTAMP   NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMP   NOT NULL DEFAULT NOW()
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_wa_quick_reply_shortcut ON wa_quick_reply (shortcut);

-- Tres de ejemplo, solo si todavía no hay ninguna. Se editan o se borran desde Configuración.
INSERT INTO wa_quick_reply (shortcut, body)
SELECT v.shortcut, v.body
FROM (VALUES
    ('hola', '¡Hola {nombre}! 👋 Gracias por escribir a Fossiles. ¿En qué te puedo ayudar?'),
    ('datos', E'Para preparar tu pedido, por favor compárteme:\n• Nombre completo\n• Dirección completa con municipio y departamento\n• Teléfono de contacto\n• NIT (o CF)\n• Forma de pago'),
    ('codigo', 'Tu código de cliente es {codigo}. Guárdalo: es solo tuyo y te servirá en tus próximas compras.')
) AS v(shortcut, body)
WHERE NOT EXISTS (SELECT 1 FROM wa_quick_reply);

-- 2) Ventas que cierra un asesor desde el chat: quedan en wa_order ligadas al chat y al mensaje que las originó.
ALTER TABLE wa_order ADD COLUMN IF NOT EXISTS source            VARCHAR(10)   NOT NULL DEFAULT 'BOT';  -- BOT | ASESOR
ALTER TABLE wa_order ADD COLUMN IF NOT EXISTS created_by        BIGINT;
ALTER TABLE wa_order ADD COLUMN IF NOT EXISTS origin_purpose    VARCHAR(20);                           -- REMARKETING, CAMPANA, CUMPLE
ALTER TABLE wa_order ADD COLUMN IF NOT EXISTS origin_message_id BIGINT;
ALTER TABLE wa_order ADD COLUMN IF NOT EXISTS customer_code     VARCHAR(16);
ALTER TABLE wa_order ADD COLUMN IF NOT EXISTS discount          NUMERIC(12,2) NOT NULL DEFAULT 0;
CREATE INDEX IF NOT EXISTS idx_wa_order_online_sale ON wa_order (online_sale_id) WHERE online_sale_id IS NOT NULL;

COMMIT;

-- Verificación: debe dar 1 tabla y 6 columnas.
SELECT (SELECT COUNT(*) FROM information_schema.tables WHERE table_name = 'wa_quick_reply') AS tabla,
       (SELECT COUNT(*) FROM information_schema.columns WHERE table_name = 'wa_order'
          AND column_name IN ('source', 'created_by', 'origin_purpose', 'origin_message_id', 'customer_code', 'discount')) AS columnas;
