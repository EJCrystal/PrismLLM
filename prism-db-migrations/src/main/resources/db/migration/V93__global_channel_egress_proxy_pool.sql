CREATE TABLE channel_egress_proxies (
    id VARCHAR(36) PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    url VARCHAR(500) NOT NULL,
    username VARCHAR(255),
    password_ciphertext TEXT NOT NULL DEFAULT '',
    password_nonce TEXT NOT NULL DEFAULT '',
    password_key_version INTEGER NOT NULL DEFAULT 1,
    password_aad_id VARCHAR(36) NOT NULL,
    origin_channel_id VARCHAR(36) REFERENCES channels(id) ON DELETE SET NULL,
    revision BIGINT NOT NULL DEFAULT 0
);

CREATE INDEX channel_egress_proxies_origin_idx ON channel_egress_proxies (origin_channel_id);
CREATE INDEX channel_keys_egress_proxy_id_idx ON channel_keys (egress_proxy_id);

DO $$
DECLARE
    source_channel RECORD;
    source_proxy JSONB;
    source_id VARCHAR(36);
    pool_id VARCHAR(36);
    auth JSONB;
BEGIN
    IF EXISTS (
        SELECT 1 FROM channels c CROSS JOIN LATERAL jsonb_array_elements(c.egress_proxies::jsonb) entry
        GROUP BY c.id, entry ->> 'id' HAVING count(*) > 1
    ) THEN
        RAISE EXCEPTION 'Duplicate egress proxy ID within the same channel';
    END IF;

    IF EXISTS (
        SELECT 1 FROM channel_keys k JOIN channels c ON c.id = k.channel_id
        WHERE k.egress_proxy_id IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM jsonb_array_elements(c.egress_proxies::jsonb) entry
            WHERE entry ->> 'id' = k.egress_proxy_id
        )
    ) THEN
        RAISE EXCEPTION 'Channel key references a missing egress proxy';
    END IF;

    FOR source_channel IN
        SELECT id, egress_proxies::JSONB AS proxies
        FROM channels
        WHERE egress_proxies <> '[]'
        ORDER BY id
    LOOP
        FOR source_proxy IN SELECT value FROM JSONB_ARRAY_ELEMENTS(source_channel.proxies) AS entries(value)
        LOOP
            source_id := source_proxy ->> 'id';
            pool_id := source_id;
            WHILE pool_id !~ '^[a-zA-Z0-9_-]+$' OR EXISTS (SELECT 1 FROM channel_egress_proxies WHERE id = pool_id) LOOP
                pool_id := GEN_RANDOM_UUID()::VARCHAR(36);
            END LOOP;
            auth := source_proxy -> 'authentication';

            INSERT INTO channel_egress_proxies (
                id, name, url, username, password_ciphertext, password_nonce,
                password_key_version, password_aad_id, origin_channel_id
            ) VALUES (
                pool_id,
                source_proxy ->> 'name',
                source_proxy ->> 'url',
                NULLIF(auth ->> 'username', ''),
                COALESCE(auth ->> 'passwordCiphertext', ''),
                COALESCE(auth ->> 'passwordNonce', ''),
                COALESCE((auth ->> 'passwordKeyVersion')::INTEGER, 1),
                source_id,
                source_channel.id
            );

            IF pool_id <> source_id THEN
                UPDATE channel_keys
                SET egress_proxy_id = pool_id
                WHERE channel_id = source_channel.id AND egress_proxy_id = source_id;
            END IF;
        END LOOP;
    END LOOP;
END $$;

UPDATE channels SET egress_proxies = '[]' WHERE egress_proxies <> '[]';

ALTER TABLE channel_keys
    ADD CONSTRAINT channel_keys_egress_proxy_fk
    FOREIGN KEY (egress_proxy_id) REFERENCES channel_egress_proxies (id) ON DELETE RESTRICT;
