alter table model_route_pins
    add column preferred_targets text not null default '[]'
        check (jsonb_typeof(preferred_targets::jsonb) = 'array'
            and jsonb_array_length(preferred_targets::jsonb) <= 3);

-- Preserve V107 ordering, with the V99 pin as the fallback for an empty or invalid list.
update model_route_pins p
set preferred_targets = coalesce((
    select jsonb_agg(jsonb_build_object('channelId', channel_id) order by first_pos)
    from (
        select btrim(value #>> '{}') as channel_id, min(pos) as first_pos
        from jsonb_array_elements(case
            when not pg_input_is_valid(p.preferred_channel_ids, 'jsonb') then '[]'::jsonb
            when jsonb_typeof(p.preferred_channel_ids::jsonb) = 'array' then p.preferred_channel_ids::jsonb
            else '[]'::jsonb
        end) with ordinality as ids(value, pos)
        where jsonb_typeof(value) = 'string' and btrim(value #>> '{}') <> ''
        group by btrim(value #>> '{}')
        order by first_pos
        limit 3
    ) channels_in_order
), case when p.pinned_channel_id is null then '[]'::jsonb
    else jsonb_build_array(jsonb_build_object('channelId', p.pinned_channel_id)) end)::text;

create index model_route_pins_targets_idx on model_route_pins using gin ((preferred_targets::jsonb) jsonb_path_ops);

drop trigger model_route_pin_channel_delete_sync on channels;
drop function sync_model_route_pin_on_channel_delete();

-- A channel deletion removes all its targets before its keys cascade. A key deletion
-- removes only that exact target, never converting it to a whole-channel preference.
create function sync_model_route_pins_on_delete() returns trigger language plpgsql as $$
declare
    removed jsonb;
    pin record;
    remaining jsonb;
    channel_ids jsonb;
begin
    if tg_table_name = 'channel_keys' then
        removed := jsonb_build_object('channelId', old.channel_id, 'credentialId', old.id);
    else
        removed := jsonb_build_object('channelId', old.id);
    end if;
    for pin in
        select model_id, preferred_targets from model_route_pins
        where preferred_targets::jsonb @> jsonb_build_array(removed)
        order by model_id for update
    loop
        select coalesce(jsonb_agg(target order by pos), '[]'::jsonb) into remaining
        from jsonb_array_elements(pin.preferred_targets::jsonb) with ordinality as targets(target, pos)
        where not (target @> removed);

        select coalesce(jsonb_agg(channel_id order by first_pos), '[]'::jsonb) into channel_ids
        from (
            select target ->> 'channelId' as channel_id, min(pos) as first_pos
            from jsonb_array_elements(remaining) with ordinality as targets(target, pos)
            group by target ->> 'channelId'
        ) channels_in_order;

        update model_route_pins
        set preferred_targets = remaining::text,
            preferred_channel_ids = channel_ids::text,
            pinned_channel_id = channel_ids ->> 0,
            revision = revision + 1,
            updated_at = (extract(epoch from clock_timestamp()) * 1000)::bigint
        where model_id = pin.model_id;
    end loop;
    return old;
end;
$$;

create trigger model_route_pin_channel_delete_sync
    before delete on channels for each row execute function sync_model_route_pins_on_delete();

create trigger model_route_pin_key_delete_sync
    before delete on channel_keys for each row execute function sync_model_route_pins_on_delete();
