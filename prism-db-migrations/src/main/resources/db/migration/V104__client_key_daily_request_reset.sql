alter table client_keys
    add column daily_request_limit bigint,
    add column daily_reset_timezone varchar(64),
    add column daily_reset_time varchar(5),
    add column quota_reset_revision bigint not null default 0,
    add column config_version bigint not null default 0;

alter table client_keys
    add constraint client_keys_daily_request_limit_non_negative
        check (daily_request_limit is null or daily_request_limit >= 0),
    add constraint client_keys_daily_reset_timezone_length
        check (daily_reset_timezone is null or char_length(daily_reset_timezone) between 1 and 64),
    add constraint client_keys_daily_reset_time_format
        check (daily_reset_time is null or daily_reset_time ~ '^([01][0-9]|2[0-3]):[0-5][0-9]$');

alter table client_key_quota_usage
    add column requests bigint not null default 0,
    add column reset_revision bigint not null default 0;

alter table client_key_quota_usage
    drop constraint client_key_quota_usage_pkey;

alter table client_key_quota_usage
    add primary key (client_key_id, reset_revision, period);

alter table client_key_quota_usage
    add constraint client_key_quota_usage_requests_non_negative check (requests >= 0);
