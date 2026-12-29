-- Interruptor del guardia «no recibir ni enviar una venta en línea que producción no ha terminado».
-- Apagado por defecto (también si la llave no existe). No hace falta correrlo para desplegar.
-- El cambio aplica de inmediato, sin reiniciar el back.

-- 1) Crear la llave, apagada (idempotente).
INSERT INTO system_config (config_key, config_value, description, created_at, updated_at)
SELECT 'bodega.envio.bloquear_sin_producir', 'false',
       'Bodega PT: true = no deja recibir por QR ni enviar una venta en línea que producción no ha terminado',
       NOW(), NOW()
WHERE NOT EXISTS (SELECT 1 FROM system_config WHERE config_key = 'bodega.envio.bloquear_sin_producir');

-- 2) ENCENDER el guardia:
-- UPDATE system_config SET config_value = 'true', updated_at = NOW()
--  WHERE config_key = 'bodega.envio.bloquear_sin_producir';

-- 3) APAGAR el guardia:
-- UPDATE system_config SET config_value = 'false', updated_at = NOW()
--  WHERE config_key = 'bodega.envio.bloquear_sin_producir';
