alter table channels
    add column protocol_base_urls text not null default '{}';
