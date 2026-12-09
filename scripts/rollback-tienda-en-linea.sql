-- Rollback de scripts/migration-tienda-en-linea.sql (2026-12-09).
-- Correr solo DESPUÉS de volver el back a una versión sin la tienda en línea.
-- Borra las fichas web, las referencias a imágenes (los archivos de S3 no se tocan) y el enlace pedido-venta.
-- Las ventas en línea creadas desde la tienda se quedan en online_sale.

BEGIN;

DROP TABLE IF EXISTS store_order;
DROP TABLE IF EXISTS product_color_image;
DROP TABLE IF EXISTS product_web;

COMMIT;
