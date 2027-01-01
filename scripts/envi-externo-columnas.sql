-- Envío interno a personas externas (tipo EXTERNO). PostgreSQL.
-- Correr ANTES de desplegar el back (ddl-auto=validate).
-- Se puede correr más de una vez.

ALTER TABLE internal_shipment_request
    ADD COLUMN IF NOT EXISTS referred_by       VARCHAR(200),
    ADD COLUMN IF NOT EXISTS payment_method    VARCHAR(30),
    ADD COLUMN IF NOT EXISTS payment_reference VARCHAR(100),
    ADD COLUMN IF NOT EXISTS payment_amount    NUMERIC(12, 2);

COMMENT ON COLUMN internal_shipment_request.referred_by IS 'EXTERNO: quién de la empresa refiere o responde por la persona externa';
COMMENT ON COLUMN internal_shipment_request.payment_method IS 'EXTERNO: EFECTIVO, DEPOSITO, TRANSFERENCIA o TARJETA; se registra al autorizar';
COMMENT ON COLUMN internal_shipment_request.payment_reference IS 'EXTERNO: boleta, autorización o referencia del pago';
COMMENT ON COLUMN internal_shipment_request.payment_amount IS 'EXTERNO: total cobrado al autorizar';
