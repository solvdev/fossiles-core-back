-- Rollback de scripts/migration-tienda-en-linea.sql (2026-12-09).
-- Correr solo DESPUÉS de volver el back a una versión sin la tienda en línea.
-- Borra las fichas web y el enlace pedido-venta. Las fotos por color no se tocan.
-- Las ventas en línea creadas desde la tienda se quedan en online_sale.

BEGIN;

DROP TABLE IF EXISTS store_order;
DROP TABLE IF EXISTS product_web;

COMMIT;
