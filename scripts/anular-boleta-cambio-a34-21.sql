-- Anula la boleta de cambio A34- 21 (INT_ESCUINT, venta original POS-20261224-0178)
-- para que el kiosko la vuelva a registrar.
--
-- Qué había procesado la boleta (autorizada 2026-12-28 08:28, sin diferencia, sin venta nueva):
--   · movimiento 58322  CAMBIO +1  CINCHO ESTEBAN NEGRO/CAFE talla 36   (stock 7 → 8)
--   · movimiento 58323  CAMBIO −1  ESTUCHE RODERICK NEGRO ACABADO ESPARTACO (stock 1 → 0)
--
-- Qué hace:
--   1. Devuelve el stock a como estaba: el cincho vuelve a salir y el estuche regresa.
--   2. Borra los dos movimientos del kardex (y corrige el saldo de los movimientos posteriores, si los hay).
--   3. Deja la boleta como ANULADA (VOID) y libera el número «A34- 21» para volver a usarlo.
--
-- Se puede correr más de una vez: si la boleta ya está anulada no hace nada.
-- Incluye las columnas de migration-kiosk-exchange-slip-void.sql (las necesita el back nuevo).

BEGIN;

ALTER TABLE kiosk_exchange_slip ADD COLUMN IF NOT EXISTS voided_at   timestamp without time zone;
ALTER TABLE kiosk_exchange_slip ADD COLUMN IF NOT EXISTS voided_by   bigint;
ALTER TABLE kiosk_exchange_slip ADD COLUMN IF NOT EXISTS void_reason varchar(1000);

-- kiosco_movement es append-only: este permiso vale solo dentro de esta transacción.
SELECT set_config('app.kiosco_movement_admin_mutation', 'true', true);

DO $$
DECLARE
    c_series   constant text := 'A34';
    c_number   constant text := 'A34- 21';
    c_reason   constant text := 'Anulada por administración para que el kiosko la registre de nuevo.';
    v_slip     kiosk_exchange_slip%ROWTYPE;
    v_stock    kiosco_stock%ROWTYPE;
    v_mov      record;
    v_delta    integer;
    v_sizes    jsonb;
    v_key      text;
    v_size_qty numeric;
    v_user     bigint;
    v_now      timestamp := (now() AT TIME ZONE 'America/Guatemala');
    v_count    integer := 0;
BEGIN
    SELECT * INTO v_slip
    FROM kiosk_exchange_slip
    WHERE series_code = c_series AND slip_number = c_number
    FOR UPDATE;

    IF NOT FOUND THEN
        RAISE NOTICE 'No hay boleta % activa en la serie % (ya anulada o no existe). No se hizo nada.', c_number, c_series;
        RETURN;
    END IF;
    IF upper(v_slip.slip_type) <> 'EXCHANGE' OR upper(v_slip.status) <> 'COMPLETED' THEN
        RAISE EXCEPTION 'La boleta % está en % / %: este script solo anula cambios completados.',
            c_number, v_slip.slip_type, v_slip.status;
    END IF;
    IF v_slip.new_sale_id IS NOT NULL THEN
        RAISE EXCEPTION 'La boleta % generó la venta %: hay que anular esa venta primero.', c_number, v_slip.new_sale_id;
    END IF;

    SELECT id INTO v_user FROM users WHERE lower(username) = 'eramirez' LIMIT 1;

    FOR v_mov IN
        SELECT m.*
        FROM kiosco_movement m
        WHERE m.id IN (
            SELECT v_slip.return_movement_id
            UNION SELECT v_slip.given_movement_id
            UNION SELECT r.return_movement_id FROM kiosk_exchange_slip_returned_item r WHERE r.exchange_slip_id = v_slip.id
            UNION SELECT g.given_movement_id  FROM kiosk_exchange_slip_given_item g    WHERE g.exchange_slip_id = v_slip.id
        )
        ORDER BY m.id DESC
    LOOP
        v_delta := v_mov.stock_after - v_mov.stock_before;

        SELECT * INTO v_stock FROM kiosco_stock WHERE id = v_mov.kiosco_stock_id FOR UPDATE;
        IF v_stock.current_stock - v_delta < 0 THEN
            RAISE EXCEPTION 'No se puede revertir el movimiento %: el stock % quedaría negativo (el producto que ingresó ya salió).',
                v_mov.id, v_stock.id;
        END IF;

        -- Productos con tallas: la talla del movimiento también se revierte.
        v_key := NULLIF(btrim(COALESCE(v_mov.size_key, '')), '');
        IF v_key IS NOT NULL AND NULLIF(btrim(COALESCE(v_stock.sizes_data, '')), '') IS NOT NULL THEN
            v_sizes := v_stock.sizes_data::jsonb;
            v_size_qty := COALESCE((v_sizes ->> v_key)::numeric, 0) - v_delta;
            IF v_size_qty < 0 THEN
                RAISE EXCEPTION 'No se puede revertir el movimiento %: la talla % quedaría negativa.', v_mov.id, v_key;
            END IF;
            v_sizes := jsonb_set(v_sizes, ARRAY[v_key], to_jsonb(round(v_size_qty, 1)), true);
            UPDATE kiosco_stock SET sizes_data = v_sizes::text WHERE id = v_stock.id;
        END IF;

        UPDATE kiosco_stock
        SET current_stock = current_stock - v_delta,
            last_updated_at = v_now,
            updated_at = v_now
        WHERE id = v_stock.id;

        -- El kardex guarda el saldo antes/después: los movimientos posteriores se recorren.
        UPDATE kiosco_movement
        SET stock_before = stock_before - v_delta,
            stock_after  = stock_after - v_delta
        WHERE kiosco_stock_id = v_mov.kiosco_stock_id AND id > v_mov.id;

        DELETE FROM kiosco_movement WHERE id = v_mov.id;
        v_count := v_count + 1;
    END LOOP;

    UPDATE kiosk_exchange_slip_returned_item SET return_movement_id = NULL WHERE exchange_slip_id = v_slip.id;
    UPDATE kiosk_exchange_slip_given_item    SET given_movement_id  = NULL WHERE exchange_slip_id = v_slip.id;

    UPDATE kiosk_exchange_slip
    SET status = 'VOID',
        slip_number = left(slip_number, 40) || ' ANULADA #' || id,
        return_movement_id = NULL,
        given_movement_id = NULL,
        voided_at = v_now,
        voided_by = v_user,
        void_reason = c_reason
    WHERE id = v_slip.id;

    RAISE NOTICE 'Boleta % anulada: % movimientos revertidos. El número queda libre.', c_number, v_count;
END $$;

SELECT set_config('app.kiosco_movement_admin_mutation', 'false', true);

-- Verificación: boleta en VOID, sin movimientos, cincho en 7 (talla 36 = 1) y estuche en 1.
SELECT id, slip_number, status, voided_at, void_reason FROM kiosk_exchange_slip WHERE id = 229;
SELECT count(*) AS movimientos_restantes
FROM kiosco_movement m JOIN kiosco_stock ks ON ks.id = m.kiosco_stock_id
WHERE ks.location_id = 8 AND (m.physical_slip_number = 'A34- 21' OR m.id IN (58322, 58323));
SELECT ks.id, p.name, ks.current_stock, ks.sizes_data
FROM kiosco_stock ks JOIN product p ON p.id = ks.product_id
WHERE ks.id IN (29198, 29449);

COMMIT;
