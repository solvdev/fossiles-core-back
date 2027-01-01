-- Tienda en línea: ficha web del producto y pedidos web. Las fotos son las de «Fotos por color» (wa_product_photo).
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
    featured    BOOLEAN      NOT NULL DEFAULT FALSE,
    -- Colores que no se muestran en la web, uno por línea.
    hidden_colors TEXT,
    legacy_code VARCHAR(30),
    created_at  TIMESTAMP,
    created_by  BIGINT,
    updated_at  TIMESTAMP,
    updated_by  BIGINT,
    CONSTRAINT uq_product_web_product UNIQUE (product_id)
);

CREATE INDEX IF NOT EXISTS idx_product_web_published
    ON product_web (published);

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
