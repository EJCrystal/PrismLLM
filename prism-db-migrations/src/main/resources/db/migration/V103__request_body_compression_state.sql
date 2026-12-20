CREATE TABLE request_body_compression_state (
    id INTEGER PRIMARY KEY,
    mode VARCHAR(16) NULL,
    status VARCHAR(20) NOT NULL,
    cursor_log_id BIGINT NOT NULL DEFAULT 0,
    scanned_rows BIGINT NOT NULL DEFAULT 0,
    processed_rows BIGINT NOT NULL DEFAULT 0,
    failed_rows BIGINT NOT NULL DEFAULT 0,
    bytes_before BIGINT NOT NULL DEFAULT 0,
    bytes_after BIGINT NOT NULL DEFAULT 0,
    last_verified_at BIGINT NULL,
    last_verified_rows BIGINT NULL,
    error TEXT NULL,
    started_at BIGINT NULL,
    updated_at BIGINT NOT NULL,
    completed_at BIGINT NULL,
    CONSTRAINT ck_request_body_compression_state_singleton CHECK (id = 1),
    CONSTRAINT ck_request_body_compression_state_status
        CHECK (status IN ('idle', 'running', 'paused', 'completed', 'failed')),
    CONSTRAINT ck_request_body_compression_state_mode
        CHECK (mode IS NULL OR mode IN ('verify', 'compress'))
);

INSERT INTO request_body_compression_state (id, status, updated_at)
VALUES (1, 'idle', (extract(epoch from now()) * 1000)::bigint);
