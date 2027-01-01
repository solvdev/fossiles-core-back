-- 12 · Fotos en las respuestas rápidas.
-- Correr ANTES de desplegar el back que lo usa. Si no se corre, las respuestas rápidas siguen igual (solo texto) y al
-- agregar una foto avisa que falta. Se puede correr más de una vez.
ALTER TABLE wa_quick_reply ADD COLUMN IF NOT EXISTS photos TEXT;  -- un enlace por línea, en el orden en que se mandan

-- Verificación: debe dar 1.
SELECT COUNT(*) AS columna FROM information_schema.columns WHERE table_name = 'wa_quick_reply' AND column_name = 'photos';
