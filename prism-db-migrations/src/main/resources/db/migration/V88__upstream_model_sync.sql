ALTER TABLE channel_keys
    ADD COLUMN auto_sync_models boolean NOT NULL DEFAULT false,
    ADD COLUMN models_synced_at bigint;

ALTER TABLE oauth_accounts
    ADD COLUMN auto_sync_models boolean NOT NULL DEFAULT false;
