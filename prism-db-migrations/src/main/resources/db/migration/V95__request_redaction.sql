CREATE TABLE redaction_settings (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    settings TEXT NOT NULL,
    updated_at BIGINT NOT NULL DEFAULT 0
);

CREATE TABLE redaction_request_logs (
    id BIGSERIAL PRIMARY KEY,
    request_id VARCHAR(64) NOT NULL,
    created_at BIGINT NOT NULL,
    client_key_id VARCHAR(64) NULL,
    client_key_name VARCHAR(200) NULL,
    model_alias VARCHAR(200) NOT NULL,
    protocol VARCHAR(32) NOT NULL,
    hit_count INTEGER NOT NULL DEFAULT 0,
    masked_count INTEGER NOT NULL DEFAULT 0,
    warned_count INTEGER NOT NULL DEFAULT 0,
    restored_count INTEGER NOT NULL DEFAULT 0,
    unrecovered_count INTEGER NOT NULL DEFAULT 0,
    blocked BOOLEAN NOT NULL DEFAULT FALSE,
    kinds_json TEXT NOT NULL DEFAULT '{}'
);
CREATE INDEX idx_redaction_request_logs_created_at ON redaction_request_logs (created_at DESC);
CREATE INDEX idx_redaction_request_logs_model ON redaction_request_logs (model_alias, created_at DESC);
CREATE INDEX idx_redaction_request_logs_client_key ON redaction_request_logs (client_key_id, created_at DESC);

CREATE TABLE redaction_hits (
    id BIGSERIAL PRIMARY KEY,
    request_id VARCHAR(64) NOT NULL,
    created_at BIGINT NOT NULL,
    placeholder VARCHAR(128) NOT NULL,
    kind VARCHAR(64) NOT NULL,
    action VARCHAR(16) NOT NULL,
    request_count INTEGER NOT NULL DEFAULT 0,
    restored_count INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX idx_redaction_hits_created_at ON redaction_hits (created_at DESC);
CREATE INDEX idx_redaction_hits_placeholder ON redaction_hits (placeholder, created_at DESC);
CREATE INDEX idx_redaction_hits_kind ON redaction_hits (kind, created_at DESC);
