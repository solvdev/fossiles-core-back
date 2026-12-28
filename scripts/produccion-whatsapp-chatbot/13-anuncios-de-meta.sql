-- 13 · Anuncios y publicaciones de Meta que traen clientes al chat (clic a WhatsApp, Messenger o Instagram).
-- Correr ANTES de desplegar el back que lo usa. Si no se corre, el bot igual ve el anuncio del que llegó el cliente,
-- pero no se puede amarrar el anuncio a un producto ni contar cuántos chats trajo. Se puede correr más de una vez.
CREATE TABLE IF NOT EXISTS wa_ad (
    id            BIGSERIAL PRIMARY KEY,
    source_id     VARCHAR(200) NOT NULL UNIQUE,   -- id del anuncio o publicación que manda Meta
    source_type   VARCHAR(20),                    -- ad / post
    platform      VARCHAR(20),                    -- canal por el que llegó el primer cliente
    headline      TEXT,
    body          TEXT,
    source_url    TEXT,
    image_url     TEXT,                           -- miniatura ya guardada en S3
    product_id    BIGINT,                         -- producto del anuncio (lo elige Marketing)
    category_id   BIGINT,                         -- o solo la categoría
    note          TEXT,                           -- indicación extra para el bot
    first_seen_at TIMESTAMP    NOT NULL,
    last_seen_at  TIMESTAMP    NOT NULL
);

CREATE TABLE IF NOT EXISTS wa_ad_hit (
    id         BIGSERIAL PRIMARY KEY,
    ad_id      BIGINT    NOT NULL REFERENCES wa_ad (id) ON DELETE CASCADE,
    contact_id BIGINT    NOT NULL,
    created_at TIMESTAMP NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_wa_ad_hit_ad      ON wa_ad_hit (ad_id, created_at);
CREATE INDEX IF NOT EXISTS idx_wa_ad_hit_contact ON wa_ad_hit (contact_id, created_at);

-- Verificación: debe dar 2.
SELECT COUNT(*) AS tablas FROM information_schema.tables WHERE table_name IN ('wa_ad', 'wa_ad_hit');
