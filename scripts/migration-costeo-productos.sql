-- Costeo de productos (2026-12-03). Idempotente. Correr ANTES de desplegar el back.
--  * cost_leather_price: precio por pie² de cada proveedor de cuero; el costo del cuero = promedio de los activos
--    y aplica a TODO el cuero (decisión del usuario: un solo promedio).
--  * product_cost_override: costo fijo de productos que no se fabrican (reventa) o que se quieren fijar a mano.
--  * product_cost_version + product_cost: versiones con fecha del costo unitario de cada producto. Las ventas de
--    un día usan la versión vigente ese día (la de fecha más reciente <= venta; antes de la primera, la primera).
--  * Permisos COSTOS.PRODUCTOS.VER / COSTOS.PRODUCTOS.EDITAR (ADMIN pasa siempre).

CREATE TABLE IF NOT EXISTS cost_leather_price (
    id             BIGSERIAL PRIMARY KEY,
    supplier_id    BIGINT REFERENCES supplier (id) ON DELETE SET NULL,
    supplier_name  VARCHAR(150)   NOT NULL,
    price_per_sqft NUMERIC(12, 4) NOT NULL CHECK (price_per_sqft >= 0),
    active         BOOLEAN        NOT NULL DEFAULT TRUE,
    sort_order     INT            NOT NULL DEFAULT 0,
    updated_at     TIMESTAMP      NOT NULL DEFAULT now(),
    updated_by     BIGINT
);

CREATE TABLE IF NOT EXISTS product_cost_override (
    product_id BIGINT PRIMARY KEY REFERENCES product (id) ON DELETE CASCADE,
    unit_cost  NUMERIC(12, 4) NOT NULL CHECK (unit_cost >= 0),
    note       VARCHAR(255),
    updated_at TIMESTAMP      NOT NULL DEFAULT now(),
    updated_by BIGINT
);

CREATE TABLE IF NOT EXISTS product_cost_version (
    id                  BIGSERIAL PRIMARY KEY,
    effective_from      DATE      NOT NULL,
    note                VARCHAR(255),
    leather_price       NUMERIC(12, 4),
    hourly_cost_mesas   NUMERIC(12, 4),
    hourly_cost_cinchos NUMERIC(12, 4),
    products_count      INT       NOT NULL DEFAULT 0,
    created_at          TIMESTAMP NOT NULL DEFAULT now(),
    created_by          BIGINT
);
CREATE INDEX IF NOT EXISTS idx_product_cost_version_from ON product_cost_version (effective_from, id);

CREATE TABLE IF NOT EXISTS product_cost (
    id            BIGSERIAL PRIMARY KEY,
    version_id    BIGINT         NOT NULL REFERENCES product_cost_version (id) ON DELETE CASCADE,
    product_id    BIGINT         NOT NULL,
    color_id      BIGINT,
    material_cost NUMERIC(12, 4) NOT NULL DEFAULT 0,
    leather_cost  NUMERIC(12, 4) NOT NULL DEFAULT 0,
    labor_cost    NUMERIC(12, 4) NOT NULL DEFAULT 0,
    total_cost    NUMERIC(12, 4) NOT NULL DEFAULT 0,
    leather_sqft  NUMERIC(12, 4),
    labor_hours   NUMERIC(10, 2),
    manual        BOOLEAN        NOT NULL DEFAULT FALSE
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_product_cost_version_product_color
    ON product_cost (version_id, product_id, COALESCE(color_id, 0));

-- Para el costo de lo vendido (ítems por venta ya tienen idx_kiosk_sale_item_sale; ventas por fecha+kiosco ya existe).

INSERT INTO permission (code, description, module, action)
SELECT 'COSTOS.PRODUCTOS.VER', 'Ver costos de productos, cuero, mano de obra y costo de lo vendido', 'COSTOS', 'VER'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code = 'COSTOS.PRODUCTOS.VER');

INSERT INTO permission (code, description, module, action)
SELECT 'COSTOS.PRODUCTOS.EDITAR', 'Editar precios de cuero, mano de obra, costos de materiales y guardar versiones de costo', 'COSTOS', 'EDITAR'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code = 'COSTOS.PRODUCTOS.EDITAR');

-- El rol de administración recibe los dos permisos (el menú solo muestra la pantalla a quien tiene el permiso).
INSERT INTO role_permission (role_id, permission_id)
SELECT r.id, p.id
FROM role r
CROSS JOIN permission p
WHERE upper(r.name) LIKE '%ADMIN%'
  AND p.code IN ('COSTOS.PRODUCTOS.VER', 'COSTOS.PRODUCTOS.EDITAR')
  AND NOT EXISTS (SELECT 1 FROM role_permission rp WHERE rp.role_id = r.id AND rp.permission_id = p.id);
