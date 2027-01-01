-- 11 · Notificaciones push de la app móvil y etiquetas del chat creadas por el equipo.
-- Correr ANTES de desplegar el back que lo usa. Si no se corre, el chat sigue igual: no hay notificaciones y solo
-- avisa que falta al crear una etiqueta. Se puede correr más de una vez.
BEGIN;

-- 1) Teléfonos que reciben el aviso cuando un cliente escribe y el bot no le contesta. La app registra su token al
--    entrar al modo «Chat ventas» y lo quita al cerrar sesión.
CREATE TABLE IF NOT EXISTS wa_push_device (
    id           BIGSERIAL PRIMARY KEY,
    token        TEXT        NOT NULL,               -- token de Firebase Cloud Messaging del teléfono
    platform     VARCHAR(10) NOT NULL DEFAULT 'ANDROID',  -- ANDROID | IOS
    user_id      BIGINT,                             -- quien inició sesión en ese teléfono
    created_at   TIMESTAMP   NOT NULL DEFAULT NOW(),
    last_seen_at TIMESTAMP   NOT NULL DEFAULT NOW()
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_wa_push_device_token ON wa_push_device (token);

-- 2) Etiquetas del chat que crea el equipo. En el contacto se siguen guardando en wa_contact.tags; aquí solo queda
--    cuáles existen, con su nombre y color.
CREATE TABLE IF NOT EXISTS wa_chat_label (
    id         BIGSERIAL PRIMARY KEY,
    tag        VARCHAR(40) NOT NULL,                 -- clave que va en wa_contact.tags (MAYÚSCULAS_CON_GUION_BAJO)
    name       VARCHAR(24) NOT NULL,                 -- como se muestra
    color      VARCHAR(10) NOT NULL DEFAULT 'gray',  -- gray, green, blue, yellow, red, purple, orange
    created_by BIGINT,
    created_at TIMESTAMP   NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMP   NOT NULL DEFAULT NOW()
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_wa_chat_label_tag ON wa_chat_label (tag);

COMMIT;

-- Verificación: debe dar 2.
SELECT COUNT(*) AS tablas FROM information_schema.tables WHERE table_name IN ('wa_push_device', 'wa_chat_label');
