-- OPV-66 (ENVP-00152, Q 9,974.00) y OPV-70 (ENVP-00158, Q 4,056.00) no salen en el reporte RUTAS CxC.
-- Causa: su único envío es el «ENVIO HISTORICO» del respaldo de cartera (08-oct), quedó CONFIRMED sin enviar;
-- CxC recorta el cargo por orden a lo despachado (= 0) y lo oculta.
-- Confirmado con el usuario (2026-12-07): Luis Felipe tiene los documentos ENVP-00152 y ENVP-00158 y deben cobrarse.
--
-- Arreglo: pasar el histórico a SENT y devolverle la nota, igual que los históricos ya enviados y que OPV-67
-- (sent_at = created_at). No se usa «Enviar» desde la app porque descontaría Bodega PT (las piezas nunca entraron).
-- No toca inventario ni el cargo. La cartera muestra el cargo completo más el costo de envío del ENVP cuando lo
-- tiene (ENVP-00158: Q 30.00), porque el envío no tiene ajuste de envío propio.
--
-- Ojo: en el sistema estas órdenes siguen en producción (OPV-66 IN_PROGRESS, OPV-70 PENDING). Esto solo las hace
-- visibles en cartera; cerrar la orden en producción es aparte.
--
-- Termina en ROLLBACK: revisar la salida y cambiar a COMMIT para aplicarlo.

BEGIN;

-- Antes
SELECT s.id, s.shipment_number, s.status, s.sent_at, s.notes, s.shipping_cost, po.code, po.status AS order_status
FROM product_shipment s
JOIN production_order po ON po.id = s.production_order_id
WHERE s.shipment_number IN ('ENVP-00152', 'ENVP-00158');

UPDATE product_shipment s
SET status     = 'SENT',
    sent_at    = s.created_at,
    notes      = 'ENVIO HISTORICO: orden anterior a Preparar envios, creado para cuentas por cobrar. Pasar a SENT si salio.',
    updated_at = now()
FROM production_order po
WHERE po.id = s.production_order_id
  AND (po.code, s.shipment_number) IN (('OPV-66', 'ENVP-00152'), ('OPV-70', 'ENVP-00158'))
  AND s.status = 'CONFIRMED'
  AND s.sent_at IS NULL
  -- es el único envío no anulado de la orden
  AND NOT EXISTS (
        SELECT 1 FROM product_shipment s2
        WHERE s2.production_order_id = s.production_order_id
          AND s2.id <> s.id
          AND s2.status NOT IN ('CANCELLED', 'DRAFT')
  )
  -- el cargo por orden sigue activo y sin envío asociado
  AND EXISTS (
        SELECT 1 FROM customer_account_entry e
        WHERE e.production_order_id = s.production_order_id
          AND e.entry_type = 'CHARGE'
          AND e.status = 'ACTIVE'
          AND e.product_shipment_id IS NULL
  );
-- Esperado: UPDATE 2

-- Después
SELECT s.id, s.shipment_number, s.status, s.sent_at, s.notes
FROM product_shipment s
WHERE s.shipment_number IN ('ENVP-00152', 'ENVP-00158');

ROLLBACK;
