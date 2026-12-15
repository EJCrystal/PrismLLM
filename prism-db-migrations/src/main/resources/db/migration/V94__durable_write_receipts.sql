create table durable_quota_receipts (
    event_id varchar(36) primary key,
    created_at bigint not null
);

create table durable_request_log_receipts (
    event_id varchar(36) primary key,
    created_at bigint not null
);

create table durable_key_outcome_receipts (
    event_id varchar(36) primary key,
    created_at bigint not null
);

create table durable_admin_audit_receipts (
    event_id varchar(36) primary key,
    created_at bigint not null
);
