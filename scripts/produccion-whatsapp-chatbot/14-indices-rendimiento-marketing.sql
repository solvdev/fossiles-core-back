-- =====================================================================================================
-- Marketing > WhatsApp: índices para que las pantallas respondan más rápido.
--
-- No cambia datos ni estructura: solo agrega índices. Se puede correr antes o después de subir el back
-- (el back funciona igual sin ellos, solo más lento) y se puede repetir sin problema.
-- Correrlo en un momento tranquilo: mientras se crea cada índice, esa tabla no acepta escrituras
-- (son segundos con el tamaño actual de las tablas).
-- =====================================================================================================

-- Resumen y bitácora: mensajes de los últimos N días.
CREATE INDEX IF NOT EXISTS idx_wa_message_created ON wa_message (created_at);

-- Resultados: el período se filtra por la hora en que salió el mensaje (enviado o, si no, creado).
CREATE INDEX IF NOT EXISTS idx_wa_message_sent_or_created ON wa_message ((COALESCE(sent_at, created_at)));

-- Bandeja de conversaciones: «¿este contacto ha escrito?», «¿contestó después?» y su último texto.
CREATE INDEX IF NOT EXISTS idx_wa_message_inbound ON wa_message (contact_id, created_at) WHERE direction = 'IN';

-- Cola del aviso con sonido (se consulta cada pocos segundos): solo los chats que piden asesor.
CREATE INDEX IF NOT EXISTS idx_wa_contact_needs_advisor ON wa_contact (last_inbound_at DESC NULLS LAST)
    WHERE tags LIKE '%,REQUIERE_ASESOR,%' AND blocked_at IS NULL;

-- Conversaciones abiertas (últimas 24 h) y orden de la bandeja.
CREATE INDEX IF NOT EXISTS idx_wa_contact_last_inbound ON wa_contact (last_inbound_at) WHERE last_inbound_at IS NOT NULL;

-- Bandeja: «ya se le vendió» y pedidos del chat por contacto.
CREATE INDEX IF NOT EXISTS idx_wa_order_contact ON wa_order (contact_id, created_at);

ANALYZE wa_message;
ANALYZE wa_contact;
ANALYZE wa_order;
