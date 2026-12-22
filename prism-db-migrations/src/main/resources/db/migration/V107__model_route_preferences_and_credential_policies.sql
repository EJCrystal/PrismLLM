alter table model_route_pins
    add column preferred_channel_ids text not null default '[]';

update model_route_pins
set preferred_channel_ids = json_build_array(pinned_channel_id)::text
where pinned_channel_id is not null;

create table model_route_credential_policies (
    model_id varchar(200) not null references model_route_pins (model_id) on delete cascade,
    channel_id varchar(36) not null references channels (id) on delete cascade,
    credential_id varchar(36) not null references channel_keys (id) on delete cascade,
    weight integer not null default 100 check (weight between 1 and 100),
    disabled boolean not null default false,
    primary key (model_id, channel_id, credential_id)
);

create index model_route_credential_policies_channel_idx
    on model_route_credential_policies (channel_id);

create index model_route_credential_policies_credential_idx
    on model_route_credential_policies (credential_id);
