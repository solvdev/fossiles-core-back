-- Requisición de cuero: Materiales entrega los pies² exactos que piden las tareas de producción.
-- Correr ANTES de arrancar el backend (ddl-auto=validate). Se puede repetir.
-- El interruptor queda apagado: con 'false' el cuero se sigue marcando desde Armar el día como hoy.
BEGIN;

-- Cabecera del vale: un folio por entrega que hace Materiales (una o varias tareas).
CREATE TABLE IF NOT EXISTS leather_requisition (
    id               BIGSERIAL PRIMARY KEY,
    code             VARCHAR(30) UNIQUE,
    received_by      VARCHAR(150) NOT NULL,
    delivered_by     VARCHAR(150),
    observations     VARCHAR(500),
    created_at       TIMESTAMP NOT NULL DEFAULT NOW(),
    created_by       BIGINT
);
CREATE INDEX IF NOT EXISTS idx_leather_requisition_created_at ON leather_requisition (created_at);

-- Cada salida del kardex sabe de qué vale salió y cuánto pedía la receta (lo entregado puede diferir).
ALTER TABLE leather_movement ADD COLUMN IF NOT EXISTS requisition_id BIGINT;
ALTER TABLE leather_movement ADD COLUMN IF NOT EXISTS expected_quantity NUMERIC(12, 3);

DO $$ BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_leather_movement_requisition') THEN
        ALTER TABLE leather_movement ADD CONSTRAINT fk_leather_movement_requisition
            FOREIGN KEY (requisition_id) REFERENCES leather_requisition (id);
    END IF;
END $$;
CREATE INDEX IF NOT EXISTS idx_leather_mov_requisition ON leather_movement (requisition_id);

-- Interruptor: true = el cuero de las tareas solo lo entrega Materiales (Entrega de Materiales → Cuero).
INSERT INTO system_config (config_key, config_value, description, created_at, updated_at)
VALUES ('produccion.cuero.entrega_por_materiales', 'false',
        'Cuero por requisición: true = solo Materiales entrega el cuero de las tareas; troquel ya no lo entrega',
        NOW(), NOW())
ON CONFLICT (config_key) DO NOTHING;

-- Permiso para entregar o devolver cuero de tareas con el interruptor encendido.
INSERT INTO permission (code, description, module, action)
SELECT 'PRODUCCION.VISTA_MATERIALES.ENTREGAR_CUERO',
       'Entregar y devolver el cuero de las tareas por requisición (Entrega de Materiales)', 'PRODUCCION', 'ENTREGAR_CUERO'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code = 'PRODUCCION.VISTA_MATERIALES.ENTREGAR_CUERO');

-- Lo reciben los roles que ya ven Entrega de Materiales.
INSERT INTO role_permission (role_id, permission_id)
SELECT DISTINCT rp.role_id, p.id
FROM role_permission rp
JOIN permission ver ON ver.id = rp.permission_id AND ver.code = 'PRODUCCION.VISTA_MATERIALES.VER'
JOIN permission p ON p.code = 'PRODUCCION.VISTA_MATERIALES.ENTREGAR_CUERO'
WHERE NOT EXISTS (SELECT 1 FROM role_permission x WHERE x.role_id = rp.role_id AND x.permission_id = p.id);

COMMIT;
