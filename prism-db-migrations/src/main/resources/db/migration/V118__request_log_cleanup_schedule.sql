-- 旧配置继续使用环境变量中的保留天数和清理间隔。
alter table retention_settings
    add column retention_days integer check (retention_days between 1 and 3650),
    add column daily_cleanup_time varchar(5) check (daily_cleanup_time ~ '^([01][0-9]|2[0-3]):[0-5][0-9]$'),
    add column daily_cleanup_timezone varchar(64) check (char_length(daily_cleanup_timezone) > 0),
    add constraint retention_settings_daily_cleanup_pair
        check ((daily_cleanup_time is null) = (daily_cleanup_timezone is null));
