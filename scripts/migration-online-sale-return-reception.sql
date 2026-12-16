-- Recepción física de los CAMBIOS de venta en línea.
-- Registrar un cambio ya no ingresa la pieza a Devoluciones: queda PENDIENTE hasta que bodega confirma que llegó.
-- Ejecutar manualmente en PostgreSQL ANTES del deploy del backend (ddl-auto=validate). Idempotente.
--
-- Lo que ya existe queda RECIBIDO (su entrada a Devoluciones ya se hizo). El DEFAULT también cubre lo que
-- registre el backend anterior mientras se despliega el nuevo, porque ese todavía ingresa al registrar.

ALTER TABLE online_sale_return
    ADD COLUMN IF NOT EXISTS reception_status VARCHAR(20) NOT NULL DEFAULT 'RECIBIDO',
    ADD COLUMN IF NOT EXISTS received_at      TIMESTAMP,
    ADD COLUMN IF NOT EXISTS received_by      BIGINT,
    ADD COLUMN IF NOT EXISTS reception_notes  VARCHAR(500);

ALTER TABLE online_sale_return_line
    ADD COLUMN IF NOT EXISTS received_quantity         INTEGER,
    ADD COLUMN IF NOT EXISTS received_damaged_quantity INTEGER;

CREATE INDEX IF NOT EXISTS idx_online_sale_return_pending
    ON online_sale_return (id) WHERE reception_status = 'PENDIENTE';

COMMENT ON COLUMN online_sale_return.reception_status IS
    'PENDIENTE = el cliente aún tiene el producto (sin inventario); RECIBIDO = ya entró a bodega; NO_RECIBIDO = cerrado sin que llegara todo.';
COMMENT ON COLUMN online_sale_return_line.received_quantity IS
    'Unidades buenas recibidas (entraron a Devoluciones). NULL = documento anterior a la recepción física: entró completo.';
COMMENT ON COLUMN online_sale_return_line.received_damaged_quantity IS
    'Unidades dañadas/usadas recibidas (entraron a Devoluciones no aptas).';

-- Para revisar: cambios de los últimos 60 días que entraron a Devoluciones al registrarse. Si alguno no ha
-- llegado físicamente, use «Aún no ha llegado» en Ventas en línea → Cambios y devoluciones.
SELECT r.id AS documento, r.created_at::timestamp(0) AS registrado, s.sale_number AS pedido,
       r.related_shipment_number AS envio_original, r.exchange_shipment_number AS envio_cambio,
       s.customer_name AS cliente, l.product_code, l.product_name, l.color_name, l.size, l.quantity
  FROM online_sale_return r
  JOIN online_sale s ON s.id = r.online_sale_id
  JOIN online_sale_return_line l ON l.return_id = r.id
 WHERE r.exchange_shipment_number IS NOT NULL
   AND r.reception_status = 'RECIBIDO' AND r.received_at IS NULL
   AND r.created_at >= CURRENT_DATE - 60
 ORDER BY r.id DESC;
