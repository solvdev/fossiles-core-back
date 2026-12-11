-- =====================================================================================================
-- WhatsApp: factura + garantía de kioscos, remarketing (venta cruzada), campañas y chatbot de venta en línea.
-- Rama: feature/remarketing-chatbot-demo. Correr ANTES de desplegar el back (sin estas tablas el módulo
-- queda apagado y el resto del sistema funciona igual).
-- Idempotente: se puede correr más de una vez.
-- =====================================================================================================

BEGIN;

-- Configuración clave/valor (tokens de Meta, llave de IA, plantillas, modo de envío...).
CREATE TABLE IF NOT EXISTS wa_setting (
    setting_key   VARCHAR(60) PRIMARY KEY,
    setting_value TEXT,
    updated_by    BIGINT,
    updated_at    TIMESTAMP
);

-- Contactos de WhatsApp. tags = ",KIOSCO,KIOSCO_MIRAF2,VENTA_LINEA,COMPRO_CINCHOS,CAMPANA_3,"
CREATE TABLE IF NOT EXISTS wa_contact (
    id              BIGSERIAL PRIMARY KEY,
    phone           VARCHAR(20)  NOT NULL UNIQUE,
    name            VARCHAR(160),
    tags            TEXT         NOT NULL DEFAULT '',
    opt_in          BOOLEAN      NOT NULL DEFAULT FALSE,
    opt_in_at       TIMESTAMP,
    opt_in_source   VARCHAR(120),
    opt_out_at      TIMESTAMP,
    bot_paused      BOOLEAN      NOT NULL DEFAULT FALSE,
    last_inbound_at TIMESTAMP,
    last_channel    VARCHAR(20),
    created_at      TIMESTAMP    NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMP    NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS wa_campaign (
    id               BIGSERIAL PRIMARY KEY,
    name             VARCHAR(160) NOT NULL,
    channel          VARCHAR(20)  NOT NULL DEFAULT 'VENTA_LINEA',
    segment_tags     TEXT,
    segment_mode     VARCHAR(5)   NOT NULL DEFAULT 'ANY',
    template_name    VARCHAR(120),
    template_lang    VARCHAR(10)  DEFAULT 'es',
    template_params  TEXT,
    preview_text     TEXT,
    bot_context      TEXT,
    status           VARCHAR(20)  NOT NULL DEFAULT 'BORRADOR',   -- BORRADOR, PROGRAMADA, ENVIADA, CANCELADA
    scheduled_at     TIMESTAMP,
    launched_at      TIMESTAMP,
    total_recipients INT          DEFAULT 0,
    created_by       BIGINT,
    created_at       TIMESTAMP    NOT NULL DEFAULT NOW(),
    updated_at       TIMESTAMP    NOT NULL DEFAULT NOW()
);

-- Todos los mensajes (salida y entrada). La cola de envío es status = 'EN_COLA'.
CREATE TABLE IF NOT EXISTS wa_message (
    id              BIGSERIAL PRIMARY KEY,
    contact_id      BIGINT REFERENCES wa_contact (id),
    phone           VARCHAR(20)  NOT NULL,
    direction       VARCHAR(3)   NOT NULL,                       -- OUT / IN
    channel         VARCHAR(20)  NOT NULL,                       -- KIOSCO / VENTA_LINEA
    purpose         VARCHAR(20)  NOT NULL,                       -- FACTURA, REMARKETING, CAMPANA, CHATBOT, MANUAL, ENTRANTE
    msg_type        VARCHAR(20)  NOT NULL,                       -- TEMPLATE / TEXT
    template_name   VARCHAR(120),
    template_lang   VARCHAR(10),
    template_params TEXT,
    body            TEXT,
    status          VARCHAR(20)  NOT NULL,                       -- EN_COLA, ENVIADO, ENTREGADO, LEIDO, FALLIDO, OMITIDO, CANCELADO, RECIBIDO
    meta_message_id VARCHAR(160),
    error           TEXT,
    bot_state       VARCHAR(20),                                 -- entrantes: PENDIENTE, PROCESANDO, RESPONDIDO, ASESOR, ERROR
    source_type     VARCHAR(30),
    source_id       BIGINT,
    campaign_id     BIGINT REFERENCES wa_campaign (id),
    attempts        INT          NOT NULL DEFAULT 0,
    scheduled_at    TIMESTAMP    NOT NULL DEFAULT NOW(),
    sent_at         TIMESTAMP,
    created_by      BIGINT,
    created_at      TIMESTAMP    NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_wa_message_queue    ON wa_message (status, scheduled_at) WHERE status = 'EN_COLA';
CREATE INDEX IF NOT EXISTS idx_wa_message_contact  ON wa_message (contact_id, created_at);
CREATE INDEX IF NOT EXISTS idx_wa_message_meta     ON wa_message (meta_message_id);
CREATE INDEX IF NOT EXISTS idx_wa_message_source   ON wa_message (source_type, source_id, purpose);
CREATE INDEX IF NOT EXISTS idx_wa_message_campaign ON wa_message (campaign_id);
CREATE INDEX IF NOT EXISTS idx_wa_message_bot      ON wa_message (bot_state) WHERE bot_state = 'PENDIENTE';

-- Garantía por venta de kiosco (se crea si el cliente aceptó WhatsApp; se activa al certificar la factura).
CREATE TABLE IF NOT EXISTS wa_warranty (
    id             BIGSERIAL PRIMARY KEY,
    kiosk_sale_id  BIGINT       NOT NULL UNIQUE,
    contact_id     BIGINT REFERENCES wa_contact (id),
    token          VARCHAR(64)  NOT NULL UNIQUE,
    customer_name  VARCHAR(160),
    phone          VARCHAR(20),
    sale_number    VARCHAR(40),
    invoice_label  VARCHAR(80),
    fel_uuid       VARCHAR(64),
    total_amount   NUMERIC(12, 2),
    starts_on      DATE,
    ends_on        DATE,
    status         VARCHAR(20)  NOT NULL DEFAULT 'PENDIENTE_FACTURA', -- PENDIENTE_FACTURA, ACTIVA, ANULADA
    created_at     TIMESTAMP    NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_wa_warranty_contact ON wa_warranty (contact_id);

-- Reglas «combina con»: si compró (producto o categoría) → ofrecer producto destino N días después.
CREATE TABLE IF NOT EXISTS wa_cross_sell_rule (
    id                 BIGSERIAL PRIMARY KEY,
    name               VARCHAR(160),
    source_category_id BIGINT,
    source_product_id  BIGINT,
    target_product_id  BIGINT,                   -- producto fijo a ofrecer, o NULL si se ofrece una categoría
    target_category_id BIGINT,                   -- categoría a ofrecer: se elige el más vendido que combine
    delay_days         INT,                      -- cantidad a esperar, en la unidad de delay_unit
    delay_unit         VARCHAR(10)  NOT NULL DEFAULT 'DIAS',   -- SEGUNDOS | MINUTOS | HORAS | DIAS | DIA_15 | DIA_30 | QUINCENA
    offer_text         TEXT,
    template_name      VARCHAR(120),
    active             BOOLEAN      NOT NULL DEFAULT TRUE,
    priority           INT          NOT NULL DEFAULT 100,
    created_at         TIMESTAMP    NOT NULL DEFAULT NOW(),
    updated_at         TIMESTAMP    NOT NULL DEFAULT NOW()
);
-- «Para quién» de la regla (DAMA, CABALLERO, NIÑO, NIÑA; NULL = cualquiera). Si ya existía la tabla, también se agrega.
ALTER TABLE wa_cross_sell_rule ADD COLUMN IF NOT EXISTS source_audience VARCHAR(20);
-- Ofrecer una categoría en vez de un producto fijo.
ALTER TABLE wa_cross_sell_rule ADD COLUMN IF NOT EXISTS target_category_id BIGINT;
ALTER TABLE wa_cross_sell_rule ALTER COLUMN target_product_id DROP NOT NULL;

ALTER TABLE wa_cross_sell_rule ADD COLUMN IF NOT EXISTS delay_unit VARCHAR(10) NOT NULL DEFAULT 'DIAS';

-- Arranca APAGADO: nada sale hasta que alguien cambie el modo a TEST (solo números de prueba) o LIVE.
INSERT INTO wa_setting (setting_key, setting_value, updated_at)
VALUES ('WA_SEND_MODE', 'OFF', NOW())
ON CONFLICT (setting_key) DO NOTHING;

-- Permisos del menú (la sincronización de permisos del front también los crea).
INSERT INTO permission (code, description, module, route_path, action)
SELECT 'MARKETING.WHATSAPP.VER', 'Ver WhatsApp y chatbot (conversaciones, campañas, bitácora)', 'MARKETING', '/whatsapp', 'VER'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code = 'MARKETING.WHATSAPP.VER');
INSERT INTO permission (code, description, module, route_path, action)
SELECT 'MARKETING.WHATSAPP.EDITAR', 'Configurar WhatsApp y chatbot (tokens, IA, reglas, campañas)', 'MARKETING', '/whatsapp', 'EDITAR'
WHERE NOT EXISTS (SELECT 1 FROM permission WHERE code = 'MARKETING.WHATSAPP.EDITAR');

-- El rol de administración recibe los dos permisos (el menú solo muestra la pantalla a quien tiene el permiso).
INSERT INTO role_permission (role_id, permission_id)
SELECT r.id, p.id
FROM role r
CROSS JOIN permission p
WHERE upper(r.name) LIKE '%ADMIN%'
  AND p.code IN ('MARKETING.WHATSAPP.VER', 'MARKETING.WHATSAPP.EDITAR')
  AND NOT EXISTS (SELECT 1 FROM role_permission rp WHERE rp.role_id = r.id AND rp.permission_id = p.id);

-- Temas de información de la tienda (guía de tallas, términos, cuentas para depósito…): texto y fotos que el bot
-- manda según lo que pregunten; los marcados send_on_order se mandan solos al registrar un pedido.
CREATE TABLE IF NOT EXISTS wa_info_topic (
    id            BIGSERIAL PRIMARY KEY,
    title         VARCHAR(120) NOT NULL,
    when_to_use   VARCHAR(500),
    body          TEXT,
    image_urls    TEXT,                                       -- una URL pública por línea
    send_on_order BOOLEAN NOT NULL DEFAULT FALSE,
    active        BOOLEAN NOT NULL DEFAULT TRUE,
    sort_order    INTEGER NOT NULL DEFAULT 0,
    updated_at    TIMESTAMP NOT NULL DEFAULT NOW(),
    updated_by    BIGINT
);

-- Fotos por color de cada producto (las va subiendo Marketing poco a poco). El bot las manda cuando el cliente pide
-- ver los colores; si un color no tiene foto, manda la foto de referencia del producto (product.image_url).
CREATE TABLE IF NOT EXISTS wa_product_photo (
    id          BIGSERIAL PRIMARY KEY,
    product_id  BIGINT NOT NULL REFERENCES product(id) ON DELETE CASCADE,
    color_name  VARCHAR(80),                                  -- NULL = foto general (sin color)
    image_url   VARCHAR(1000) NOT NULL,
    sort_order  INTEGER NOT NULL DEFAULT 0,
    created_at  TIMESTAMP NOT NULL DEFAULT NOW(),
    created_by  BIGINT
);
CREATE INDEX IF NOT EXISTS idx_wa_product_photo_product ON wa_product_photo (product_id);

-- Pedidos que toma el bot. Contra entrega en modo LIVE se vuelve venta en línea de una vez (VENTA_CREADA);
-- depósito y VisaLink quedan en BORRADOR hasta que un asesor los confirma con el número de boleta o de
-- autorización (ahí se crea la venta). Así ningún pedido sin pago entra a producción, al libro ni a reportes.
CREATE TABLE IF NOT EXISTS wa_order (
    id             BIGSERIAL PRIMARY KEY,
    contact_id     BIGINT REFERENCES wa_contact (id),
    phone          VARCHAR(20),
    status         VARCHAR(20)   NOT NULL DEFAULT 'BORRADOR',   -- BORRADOR, CREANDO, VENTA_CREADA, DESCARTADO
    payment_method VARCHAR(20)   NOT NULL,                      -- CONTRA_ENTREGA, DEPOSITO, VISALINK
    customer_name  VARCHAR(160),
    data           TEXT          NOT NULL,                      -- JSON con cliente, dirección y productos resueltos
    total          NUMERIC(12,2),
    test_mode      BOOLEAN       NOT NULL DEFAULT FALSE,        -- tomado con el modo de envío en TEST
    online_sale_id BIGINT,
    reference      VARCHAR(80),
    note           TEXT,
    error          TEXT,
    created_at     TIMESTAMP     NOT NULL DEFAULT NOW(),
    resolved_at    TIMESTAMP,
    resolved_by    BIGINT
);
CREATE INDEX IF NOT EXISTS idx_wa_order_status ON wa_order (status, created_at);

-- Cuando una asesora contesta (desde la app de WhatsApp Business o desde el sistema), el bot se calla en ese chat
-- hasta esta hora (setting ADVISOR_PAUSE_MINUTES). bot_paused sigue siendo la pausa indefinida (pide asesor).
ALTER TABLE wa_contact ADD COLUMN IF NOT EXISTS bot_paused_until TIMESTAMP;
-- Contacto bloqueado desde Conversaciones (el bot no contesta y no se le manda nada).
ALTER TABLE wa_contact ADD COLUMN IF NOT EXISTS blocked_at TIMESTAMP;

-- Meta puede mandar el mismo mensaje dos veces al mismo tiempo: el índice único impide guardarlo doble (el back
-- inserta con ON CONFLICT DO NOTHING). Antes se borran repetidos que hubieran entrado (se queda el primero).
DELETE FROM wa_message d USING wa_message k
 WHERE d.direction = 'IN' AND k.direction = 'IN' AND d.meta_message_id IS NOT NULL
   AND d.meta_message_id = k.meta_message_id AND d.id > k.id;
CREATE UNIQUE INDEX IF NOT EXISTS uq_wa_message_inbound_meta ON wa_message (meta_message_id) WHERE direction = 'IN';

-- Consumo de IA por respuesta: tokens, modelo y costo estimado (con los precios configurados en ese momento).
-- purpose: BOT (respuesta a un cliente), PRUEBA (probador / pruebas del bot), JUEZ (revisión con IA), CORRECCION.
CREATE TABLE IF NOT EXISTS wa_ai_usage (
    id            BIGSERIAL PRIMARY KEY,
    contact_id    BIGINT,
    purpose       VARCHAR(20)   NOT NULL,
    provider      VARCHAR(30),
    model         VARCHAR(100),
    input_tokens  INTEGER       NOT NULL DEFAULT 0,
    output_tokens INTEGER       NOT NULL DEFAULT 0,
    rounds        INTEGER       NOT NULL DEFAULT 1,
    ok            BOOLEAN       NOT NULL DEFAULT TRUE,
    cost_usd      NUMERIC(12,6),
    created_at    TIMESTAMP     NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_wa_ai_usage_created ON wa_ai_usage (created_at);
CREATE INDEX IF NOT EXISTS idx_wa_ai_usage_contact ON wa_ai_usage (contact_id);

-- Código de cliente: cada garantía tiene un código corto y fácil de dictar (FOS-7K3P, sin O/0 ni I/1). Sirve para
-- reclamar la garantía y como descuento en la siguiente compra, solo con el mismo celular de la venta original.
ALTER TABLE wa_warranty ADD COLUMN IF NOT EXISTS code VARCHAR(16);
-- El código es del cliente (script 05): varias garantías lo comparten, por eso el índice no es único.
CREATE INDEX IF NOT EXISTS idx_wa_warranty_code ON wa_warranty (code) WHERE code IS NOT NULL;
-- Garantías que ya existían: se les genera su código (reintenta si choca con uno existente).
DO $$
DECLARE
    r RECORD;
    alphabet CONSTANT TEXT := 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
    candidate TEXT;
BEGIN
    FOR r IN SELECT id FROM wa_warranty WHERE code IS NULL LOOP
        LOOP
            candidate := 'FOS-';
            FOR i IN 1..4 LOOP
                candidate := candidate || SUBSTR(alphabet, 1 + FLOOR(RANDOM() * 32)::INT, 1);
            END LOOP;
            EXIT WHEN NOT EXISTS (SELECT 1 FROM wa_warranty WHERE code = candidate);
        END LOOP;
        UPDATE wa_warranty SET code = candidate WHERE id = r.id;
    END LOOP;
END $$;

-- Usos del código como descuento. Anular la venta revierte el uso (reverted_at) y el código vuelve a servir.
CREATE TABLE IF NOT EXISTS wa_code_redemption (
    id              BIGSERIAL PRIMARY KEY,
    warranty_id     BIGINT        NOT NULL REFERENCES wa_warranty (id),
    code            VARCHAR(16)   NOT NULL,
    contact_id      BIGINT,
    channel         VARCHAR(20)   NOT NULL,                 -- KIOSCO (en línea: pendiente)
    sale_id         BIGINT        NOT NULL,
    sale_number     VARCHAR(40),
    sale_total      NUMERIC(12,2),
    discount_amount NUMERIC(12,2) NOT NULL,
    created_by      BIGINT,
    created_at      TIMESTAMP     NOT NULL DEFAULT NOW(),
    reverted_at     TIMESTAMP,
    revert_reason   VARCHAR(200)
);
CREATE INDEX IF NOT EXISTS idx_wa_code_redemption_warranty ON wa_code_redemption (warranty_id);
CREATE UNIQUE INDEX IF NOT EXISTS uq_wa_code_redemption_sale ON wa_code_redemption (channel, sale_id) WHERE reverted_at IS NULL;

-- Reglas del bot (Configuración > Reglas del bot). Las crea Marketing desde la pantalla; el bot las relee cada minuto.
-- Solo recortan lo que devuelven las herramientas del bot (nunca le abren datos nuevos). Tipos:
--   NO_OFRECER          conditions = JSON [{field, op, value}] (todas deben cumplirse): esos productos no se ofrecen.
--   MARCA               value = marcas separadas por coma: no se ofrecen productos con esa marca en el nombre y se
--                       quita del nombre en ventas y textos.
--   QUITAR_PALABRA      value = palabras: se quitan del nombre que ve el cliente (el producto sí se ofrece).
--   NO_ES_MARCA         value = palabras del stock de Entrecueros que no son marca (no se quitan del nombre).
--   COLORES             conditions + value = colores que se fabrican; gana la primera por prioridad.
--   UBICACION_NO_CUENTA value = códigos de ubicación que no cuentan como kiosco con unidades.
--   PASAR_ASESORA       keywords = palabras del cliente; value = mensaje que se le manda (opcional).
--   INSTRUCCION         value = texto que va al prompt; keywords opcionales (solo si el cliente las menciona).
-- system_key marca las reglas que venían fijas en el código (se cargan una vez; después se editan como cualquiera).
CREATE TABLE IF NOT EXISTS wa_bot_rule (
    id          BIGSERIAL PRIMARY KEY,
    kind        VARCHAR(30)  NOT NULL,
    name        VARCHAR(120) NOT NULL,
    conditions  TEXT,
    value       TEXT,
    keywords    TEXT,
    priority    INTEGER      NOT NULL DEFAULT 100,
    active      BOOLEAN      NOT NULL DEFAULT TRUE,
    note        VARCHAR(500),
    system_key  VARCHAR(40),
    created_by  BIGINT,
    created_at  TIMESTAMP    NOT NULL DEFAULT NOW(),
    updated_by  BIGINT,
    updated_at  TIMESTAMP    NOT NULL DEFAULT NOW()
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_wa_bot_rule_system_key ON wa_bot_rule (system_key) WHERE system_key IS NOT NULL;

INSERT INTO wa_bot_rule (kind, name, conditions, value, keywords, priority, active, note, system_key) VALUES
('MARCA', 'Marcas de terceros', NULL,
 'TOMMY HILFIGER, HILFIGER, TOMMY, LACOSTE, LEVIS, NAUTICA, TIMBERLAND, ABERCROMBIE, CALVIN KLEIN, RALPH LAUREN, GUESS',
 NULL, 100, TRUE, 'Productos con la marca en el nombre (foto con logo) no se ofrecen en línea.', 'MARCAS'),
('NO_ES_MARCA', 'Condiciones del stock que no son marca', NULL, 'NUEVO, VIEJO, NINO, NIÑO, DAMA, SINTETICO',
 NULL, 100, TRUE, 'Las marcas del stock de Entrecueros se quitan solas del nombre; estas palabras no.', 'NO_MARCAS'),
('NO_OFRECER', 'Cinchos Z- no van en línea', '[{"field":"CODIGO","op":"EMPIEZA","value":"Z-"}]', NULL,
 NULL, 100, TRUE, NULL, 'PREFIJO_Z'),
('NO_OFRECER', 'Solo de Entrecueros sin movimiento',
 '[{"field":"ENTRECUEROS","op":"SIN_MOVIMIENTO_DIAS","value":"365"}]', NULL, NULL, 100, TRUE,
 'Se ofrece si también tiene stock en Bodega PT o en un kiosco, o ventas fuera de Entrecueros en esos días.', 'SOLO_ENTRECUEROS'),
('UBICACION_NO_CUENTA', 'Kiosco de prueba y Entrecueros', NULL, 'TST, ETRC', NULL, 100, TRUE, NULL, 'UBICACIONES'),
('COLORES', 'Cinchos reversibles', '[{"field":"TIPO_CINCHO","op":"ES","value":"REVERSIBLE"}]',
 'Negro/Café, Negro/Gena, Café/Gena', NULL, 10, TRUE, NULL, 'COLORES_REVERSIBLE'),
('COLORES', 'Cinchos casual y de niño', '[{"field":"CINCHO","op":"ES","value":"SI"}]', 'Negro, Café, Gena',
 NULL, 20, TRUE, 'Los demás productos usan los colores de su receta de cuero.', 'COLORES_CINCHO'),
('PASAR_ASESORA', 'Mayoristas y personalizados', NULL,
 'Te paso con un asesor para darte el precio por mayor 😊 En un momento te escribe por aquí.',
 'mayorista, al por mayor, por mayoreo, por docena, personalizado, personalizada, grabado', 100, FALSE,
 'Apagada al cargar: el prompt ya lo maneja. Encenderla pasa el chat sin preguntarle a la IA.', 'ASESORA_MAYORISTA')
ON CONFLICT (system_key) WHERE system_key IS NOT NULL DO NOTHING;

-- Facebook Messenger e Instagram en el mismo módulo. Esos clientes no traen celular: wa_contact.phone guarda su id con
-- prefijo («fb:<PSID>», «ig:<IGSID>», hasta 40 caracteres) y customer_phone el celular que den en el chat (para ligar
-- sus pedidos y ventas). platform dice por dónde escribe; los mensajes usan channel MESSENGER / INSTAGRAM.
-- Ensanchar un VARCHAR en PostgreSQL no reescribe la tabla.
ALTER TABLE wa_contact ALTER COLUMN phone TYPE VARCHAR(40);
ALTER TABLE wa_message ALTER COLUMN phone TYPE VARCHAR(40);
ALTER TABLE wa_contact ADD COLUMN IF NOT EXISTS platform VARCHAR(12) NOT NULL DEFAULT 'WHATSAPP';
ALTER TABLE wa_contact ADD COLUMN IF NOT EXISTS platform_user_id VARCHAR(64);
ALTER TABLE wa_contact ADD COLUMN IF NOT EXISTS customer_phone VARCHAR(20);
CREATE INDEX IF NOT EXISTS idx_wa_contact_platform ON wa_contact (platform) WHERE platform <> 'WHATSAPP';

-- Sexo y cumpleaños del cliente (los anota la encargada en el cobro o se editan en Contactos). El cumpleaños va sin
-- año: día y mes. El sistema pone solas las etiquetas HOMBRE / MUJER y CUMPLE_01..CUMPLE_12 para segmentar campañas.
-- Agregar columnas sin DEFAULT no reescribe la tabla.
ALTER TABLE wa_contact ADD COLUMN IF NOT EXISTS gender VARCHAR(10);
ALTER TABLE wa_contact ADD COLUMN IF NOT EXISTS birth_day SMALLINT;
ALTER TABLE wa_contact ADD COLUMN IF NOT EXISTS birth_month SMALLINT;
CREATE INDEX IF NOT EXISTS idx_wa_contact_birthday ON wa_contact (birth_month, birth_day) WHERE birth_month IS NOT NULL;

-- Descuento de cumpleaños: el uso del código queda marcado con reason = 'CUMPLE' (una vez por cumpleaños). Los usos
-- normales del código llevan reason NULL.
ALTER TABLE wa_code_redemption ADD COLUMN IF NOT EXISTS reason VARCHAR(20);
CREATE INDEX IF NOT EXISTS idx_wa_code_redemption_reason ON wa_code_redemption (contact_id, created_at) WHERE reason IS NOT NULL;

COMMIT;
