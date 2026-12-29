-- Historial de órdenes: la bitácora de actividad guarda además el resultado de cada acción
-- (código HTTP) y, cuando el sistema la rechazó, el mensaje que vio el usuario.
-- Correr ANTES de desplegar el back (el arranque valida el esquema). Idempotente.

ALTER TABLE user_activity_log ADD COLUMN IF NOT EXISTS status_code integer;
ALTER TABLE user_activity_log ADD COLUMN IF NOT EXISTS error_message varchar(500);

-- El historial busca por fecha y luego por ruta; sin este índice recorre toda la bitácora.
CREATE INDEX IF NOT EXISTS idx_user_activity_log_created_at
    ON user_activity_log (created_at);
