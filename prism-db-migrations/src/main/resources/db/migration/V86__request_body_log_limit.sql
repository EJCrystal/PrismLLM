ALTER TABLE retention_settings
    ADD COLUMN request_body_log_limit_kib INTEGER NOT NULL DEFAULT 64;
