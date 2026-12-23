-- =====================================================================================
-- Salidas especiales de Bodega PT y Devoluciones
--
-- Producto que sale de bodega sin ser envío ni venta: lo tomó gerencia, regalo, muestra, fotos,
-- dañado u otro caso. Cada salida descarga la existencia en el momento y deja su movimiento de
-- kardex SPECIAL_OUTFLOW (no es un ajuste). Lo que regresa entra con SPECIAL_OUTFLOW_RETURN.
--
-- Correr ANTES de desplegar el back. Se puede correr más de una vez.
-- =====================================================================================

CREATE SEQUENCE IF NOT EXISTS special_outflow_number_seq START 1;

CREATE TABLE IF NOT EXISTS special_outflow (
    id                BIGSERIAL PRIMARY KEY,
    outflow_number    VARCHAR(20)    NOT NULL UNIQUE,
    outflow_date      TIMESTAMP      NOT NULL,
    location_id       BIGINT         NOT NULL,
    product_id        BIGINT         NOT NULL,
    color_id          BIGINT,
    size_label        VARCHAR(50),
    quantity          NUMERIC(12, 3) NOT NULL CHECK (quantity > 0),
    returned_quantity NUMERIC(12, 3) NOT NULL DEFAULT 0,
    reason            VARCHAR(20)    NOT NULL,
    taken_by          VARCHAR(120)   NOT NULL,
    note              VARCHAR(500),
    returnable        BOOLEAN        NOT NULL DEFAULT FALSE,
    unit_cost         NUMERIC(12, 4),
    created_by        BIGINT,
    created_by_label  VARCHAR(80),
    created_at        TIMESTAMP      NOT NULL DEFAULT NOW(),
    CHECK (returned_quantity >= 0 AND returned_quantity <= quantity)
);

CREATE INDEX IF NOT EXISTS idx_special_outflow_date ON special_outflow (outflow_date, id);
CREATE INDEX IF NOT EXISTS idx_special_outflow_product ON special_outflow (product_id, color_id);

CREATE TABLE IF NOT EXISTS special_outflow_return (
    id               BIGSERIAL PRIMARY KEY,
    outflow_id       BIGINT         NOT NULL REFERENCES special_outflow (id),
    quantity         NUMERIC(12, 3) NOT NULL CHECK (quantity > 0),
    note             VARCHAR(500),
    created_by       BIGINT,
    created_by_label VARCHAR(80),
    created_at       TIMESTAMP      NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_special_outflow_return_outflow ON special_outflow_return (outflow_id);

-- Permisos propios (ADMIN siempre puede).
INSERT INTO permission (code, description, module, action)
SELECT 'INVENTARIOS.SALIDAS_ESPECIALES.VER', 'Ver las salidas especiales de Bodega PT y Devoluciones', 'INVENTARIOS', 'VER'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code = 'INVENTARIOS.SALIDAS_ESPECIALES.VER');

INSERT INTO permission (code, description, module, action)
SELECT 'INVENTARIOS.SALIDAS_ESPECIALES.CREAR', 'Registrar salidas especiales y su regreso a bodega', 'INVENTARIOS', 'CREAR'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code = 'INVENTARIOS.SALIDAS_ESPECIALES.CREAR');

-- Quien hoy hace ajustes de inventario recibe los dos permisos; quien solo los ve, el de ver.
INSERT INTO role_permission (role_id, permission_id)
SELECT DISTINCT rp.role_id, p.id
FROM role_permission rp
JOIN permission src ON src.id = rp.permission_id
JOIN permission p ON (src.code IN ('INVENTARIOS.AJUSTES_PRODUCTOS.CREAR', 'INVENTARIOS.AJUSTES_MATERIALES.CREAR')
                          AND p.code IN ('INVENTARIOS.SALIDAS_ESPECIALES.VER', 'INVENTARIOS.SALIDAS_ESPECIALES.CREAR'))
                  OR (src.code IN ('INVENTARIOS.AJUSTES_PRODUCTOS.VER', 'INVENTARIOS.AJUSTES_MATERIALES.VER')
                          AND p.code = 'INVENTARIOS.SALIDAS_ESPECIALES.VER')
WHERE NOT EXISTS (SELECT 1 FROM role_permission x WHERE x.role_id = rp.role_id AND x.permission_id = p.id);
