-- Channel tags are used by reusable route profiles.
alter table channels add column tags text not null default '[]';

create table model_route_profiles (
    id varchar(36) primary key,
    name varchar(100) not null unique,
    revision bigint not null default 0 check (revision >= 0),
    created_at bigint not null,
    updated_at bigint not null
);

create table model_route_profile_entries (
    profile_id varchar(36) not null references model_route_profiles (id) on delete cascade,
    position integer not null check (position >= 0),
    selector_type varchar(16) not null check (selector_type in ('channel', 'channel_key', 'channel_tag')),
    channel_id varchar(36) references channels (id) on delete cascade,
    key_id varchar(36) references channel_keys (id) on delete cascade,
    tag varchar(64),
    primary key (profile_id, position),
    check (
        (selector_type = 'channel' and channel_id is not null and key_id is null and tag is null)
        or (selector_type = 'channel_key' and channel_id is not null and key_id is not null and tag is null)
        or (selector_type = 'channel_tag' and channel_id is null and key_id is null and tag is not null)
    )
);

create table model_route_rules (
    id varchar(36) primary key,
    name varchar(100) not null unique,
    enabled boolean not null default true,
    priority integer not null default 0,
    match_type varchar(16) not null check (match_type in ('exact', 'prefix', 'glob', 'regex')),
    model_pattern varchar(200) not null,
    profile_id varchar(36) not null references model_route_profiles (id) on delete restrict,
    stop boolean not null default false,
    revision bigint not null default 0 check (revision >= 0),
    created_at bigint not null,
    updated_at bigint not null
);

create index model_route_rules_enabled_priority_idx on model_route_rules (enabled, priority);
