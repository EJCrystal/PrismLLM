-- Global switch for routing models that have no explicit per-model route.
create table model_routing_settings (
    id integer primary key,
    auto_route_enabled boolean not null default false,
    updated_at bigint not null
);

insert into model_routing_settings (id, auto_route_enabled, updated_at)
values (1, false, (extract(epoch from transaction_timestamp()) * 1000)::bigint);

-- manual: use saved entries; auto: derive from channel/key priorities; disabled: stop the model.
-- rules/augment are reserved for the route-rule phase and are accepted by the constraint now.
alter table model_credential_routes
    add column mode varchar(16) not null default 'manual'
    check (mode in ('manual', 'auto', 'rules', 'augment', 'disabled'));
