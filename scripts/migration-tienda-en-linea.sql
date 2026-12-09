-- Tienda en línea: ficha web del producto, imágenes por color y pedidos web.
-- Fecha: 2026-12-09
-- Correr ANTES de desplegar el back (spring.jpa.hibernate.ddl-auto=validate).
-- Idempotente: se puede correr más de una vez.

BEGIN;

-- Ficha del producto para la tienda (un producto = una ficha).
CREATE TABLE IF NOT EXISTS product_web (
    id          BIGSERIAL PRIMARY KEY,
    product_id  BIGINT       NOT NULL REFERENCES product (id),
    published   BOOLEAN      NOT NULL DEFAULT FALSE,
    web_name    VARCHAR(150),
    -- DAMAS | CABALLEROS | NINOS
    department  VARCHAR(20),
    -- slug: billeteras, bolsos, cinchos, cosmetiqueras, monederos, maletines, accesorios, portachequeras, tarjeteros
    section     VARCHAR(40),
    web_group   VARCHAR(80),
    description TEXT,
    sort_order  INT          NOT NULL DEFAULT 0,
    legacy_code VARCHAR(30),
    created_at  TIMESTAMP,
    created_by  BIGINT,
    updated_at  TIMESTAMP,
    updated_by  BIGINT,
    CONSTRAINT uq_product_web_product UNIQUE (product_id)
);

CREATE INDEX IF NOT EXISTS idx_product_web_published
    ON product_web (published);

-- Imágenes del producto. color_id NULL = imagen general (no es de un color).
CREATE TABLE IF NOT EXISTS product_color_image (
    id         BIGSERIAL PRIMARY KEY,
    product_id BIGINT       NOT NULL REFERENCES product (id),
    color_id   BIGINT       NULL REFERENCES colors (id),
    url        VARCHAR(500) NOT NULL,
    thumb_url  VARCHAR(500),
    sort_order INT          NOT NULL DEFAULT 0,
    legacy_ref VARCHAR(120),
    created_at TIMESTAMP,
    created_by BIGINT
);

CREATE INDEX IF NOT EXISTS idx_product_color_image_product_color_sort
    ON product_color_image (product_id, color_id, sort_order);

-- La carga desde la tienda vieja se puede repetir sin duplicar imágenes.
CREATE UNIQUE INDEX IF NOT EXISTS uq_product_color_image_legacy_ref
    ON product_color_image (product_id, legacy_ref)
    WHERE legacy_ref IS NOT NULL;

-- Pedido de la tienda ya convertido en venta en línea (un pedido = una venta).
CREATE TABLE IF NOT EXISTS store_order (
    id             BIGSERIAL PRIMARY KEY,
    store_order_id VARCHAR(64) NOT NULL,
    -- ON DELETE CASCADE: borrar la venta desde el ERP sigue funcionando igual que antes.
    online_sale_id BIGINT      NOT NULL REFERENCES online_sale (id) ON DELETE CASCADE,
    created_at     TIMESTAMP,
    CONSTRAINT uq_store_order_store_order_id UNIQUE (store_order_id)
);

CREATE INDEX IF NOT EXISTS idx_store_order_online_sale
    ON store_order (online_sale_id);

COMMIT;
