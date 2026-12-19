alter table channel_keys
    drop column priority,
    drop column weight;

alter table channels
    drop column priority,
    drop column tags;
