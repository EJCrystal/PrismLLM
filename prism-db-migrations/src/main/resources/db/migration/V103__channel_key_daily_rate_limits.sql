alter table channel_keys
    add column quota_reset_revision bigint not null default 0,
    add column config_version bigint not null default 0;

alter table channel_key_rate_limits
    add column daily_request_limit bigint,
    add column daily_token_limit bigint,
    add column daily_usd_limit numeric(18, 8),
    add column daily_reset_timezone varchar(64),
    add column daily_reset_time varchar(5);

alter table channel_key_rate_limits
    add constraint channel_key_rate_limits_daily_request_limit_non_negative
        check (daily_request_limit is null or daily_request_limit >= 0),
    add constraint channel_key_rate_limits_daily_token_limit_non_negative
        check (daily_token_limit is null or daily_token_limit >= 0),
    add constraint channel_key_rate_limits_daily_usd_limit_non_negative
        check (daily_usd_limit is null or daily_usd_limit >= 0),
    add constraint channel_key_rate_limits_daily_reset_timezone_length
        check (daily_reset_timezone is null or char_length(daily_reset_timezone) between 1 and 64),
    add constraint channel_key_rate_limits_daily_reset_time_format
        check (daily_reset_time is null or daily_reset_time ~ '^([01][0-9]|2[0-3]):[0-5][0-9]$');

alter table channel_key_rate_limits
    drop constraint ck_channel_key_rate_limit_enabled_value;

alter table channel_key_rate_limits
    add constraint ck_channel_key_rate_limit_enabled_value
        check (
            not enabled or requests_per_minute is not null or max_concurrent_requests is not null
                or daily_request_limit is not null or daily_token_limit is not null or daily_usd_limit is not null
        );

create table channel_key_daily_usage (
    channel_key_id varchar(36) not null references channel_keys (id) on delete cascade,
    reset_revision bigint not null default 0,
    period bigint not null,
    requests bigint not null default 0,
    tokens bigint not null default 0,
    usd_cost numeric(18, 8) not null default 0,
    primary key (channel_key_id, reset_revision, period)
);

alter table channel_key_daily_usage
    add constraint channel_key_daily_usage_requests_non_negative check (requests >= 0),
    add constraint channel_key_daily_usage_tokens_non_negative check (tokens >= 0),
    add constraint channel_key_daily_usage_usd_cost_non_negative check (usd_cost >= 0);
