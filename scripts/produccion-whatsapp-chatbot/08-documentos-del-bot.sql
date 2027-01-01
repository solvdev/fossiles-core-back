-- 08 · Documentos del bot (Marketing > WhatsApp y Chatbot > Configuración > «Documentos del bot»).
-- Correr ANTES de desplegar el back que lo usa. Si no se corre, el bot sigue igual: solo no se pueden subir documentos.
-- Se puede correr más de una vez.

CREATE TABLE IF NOT EXISTS wa_bot_document (
    id         BIGSERIAL PRIMARY KEY,
    title      VARCHAR(120) NOT NULL,
    content    TEXT         NOT NULL,                -- texto leído del archivo (se puede editar en pantalla)
    file_name  VARCHAR(255),                         -- archivo de donde salió; NULL = escrito a mano
    active     BOOLEAN      NOT NULL DEFAULT TRUE,
    updated_by BIGINT,
    updated_at TIMESTAMP    NOT NULL DEFAULT NOW()
);

COMMENT ON TABLE wa_bot_document IS 'Preguntas frecuentes y habilidades que el bot recibe como contexto en cada respuesta.';

-- Verificación: debe devolver 1.
SELECT COUNT(*) AS tabla_wa_bot_document
FROM information_schema.tables
WHERE table_name = 'wa_bot_document';
