CREATE TABLE upstream_model_sync_settings (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    cron_expression VARCHAR(100) NOT NULL,
    updated_at BIGINT NOT NULL DEFAULT 0
);

INSERT INTO upstream_model_sync_settings (id, cron_expression, updated_at)
VALUES (1, '*/5 * * * *', 0);
