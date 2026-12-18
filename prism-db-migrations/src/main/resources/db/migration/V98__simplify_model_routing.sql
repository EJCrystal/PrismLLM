drop table if exists model_route_rules cascade;
drop table if exists model_route_profile_entries cascade;
drop table if exists model_route_profiles cascade;
drop table if exists model_routing_policies cascade;
drop table if exists model_routing_settings cascade;
drop table if exists model_credential_route_entries cascade;
drop table if exists model_credential_routes cascade;

create table model_route_pins (
    model_id varchar(200) primary key,
    pinned_channel_id varchar(36) references channels (id) on delete set null,
    revision bigint not null default 0 check (revision >= 0),
    updated_at bigint not null
);
