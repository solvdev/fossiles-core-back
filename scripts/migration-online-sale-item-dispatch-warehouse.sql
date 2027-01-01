-- Venta en línea: bodega elegida por línea (DEVOLUCIONES | BODEGA_PT). NULL = Devoluciones primero.
-- Correr ANTES de desplegar el back: Hibernate valida el esquema y sin la columna no arranca. Se puede repetir.
ALTER TABLE online_sale_item
    ADD COLUMN IF NOT EXISTS dispatch_warehouse VARCHAR(20);
