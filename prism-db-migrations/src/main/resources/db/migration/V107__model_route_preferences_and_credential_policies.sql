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

create function sync_model_route_pin_on_channel_delete() returns trigger language plpgsql as $$
declare
    pin record;
    current_ids jsonb;
    remaining_ids jsonb;
    next_pinned varchar(36);
begin
    for pin in
        select model_id, preferred_channel_ids, pinned_channel_id
        from model_route_pins
        where pinned_channel_id = old.id
           or (
               pg_input_is_valid(preferred_channel_ids, 'jsonb')
               and jsonb_typeof(preferred_channel_ids::jsonb) = 'array'
               and preferred_channel_ids::jsonb @> to_jsonb(old.id::text)::jsonb
           )
        for update
    loop
        current_ids := case
            when pg_input_is_valid(pin.preferred_channel_ids, 'jsonb')
                and jsonb_typeof(pin.preferred_channel_ids::jsonb) = 'array'
                then pin.preferred_channel_ids::jsonb
            else '[]'::jsonb
        end;
        if jsonb_array_length(current_ids) = 0 then
            current_ids := case
                when pin.pinned_channel_id is null then '[]'::jsonb
                else jsonb_build_array(pin.pinned_channel_id)
            end;
        end if;
        select coalesce(jsonb_agg(elem order by ord), '[]'::jsonb)
        into remaining_ids
        from jsonb_array_elements_text(current_ids) with ordinality as entries(elem, ord)
        where elem <> old.id
          and exists (select 1 from channels c where c.id = elem);
        next_pinned := remaining_ids ->> 0;
        update model_route_pins
        set preferred_channel_ids = remaining_ids::text,
            pinned_channel_id = next_pinned,
            revision = revision + 1,
            updated_at = (extract(epoch from clock_timestamp()) * 1000)::bigint
        where model_id = pin.model_id;
    end loop;
    return old;
end;
$$;

create trigger model_route_pin_channel_delete_sync
    before delete on channels
    for each row
    execute function sync_model_route_pin_on_channel_delete();
