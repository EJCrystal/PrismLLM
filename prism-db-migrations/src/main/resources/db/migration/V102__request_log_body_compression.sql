ALTER TABLE request_log_bodies
    ALTER COLUMN body_base64 DROP NOT NULL,
    ADD COLUMN body_gzip BYTEA NULL;

-- 新正文已是 gzip 数据，不再交给 TOAST 重复压缩。
ALTER TABLE request_log_bodies
    ALTER COLUMN body_gzip SET STORAGE EXTERNAL;

ALTER TABLE request_log_bodies
    ADD CONSTRAINT ck_request_log_bodies_payload
    CHECK (body_base64 IS NOT NULL OR body_gzip IS NOT NULL);
