alter table channel_keys
    add column weight integer not null default 1 check (weight between 1 and 1000);

create table model_routing_policies (
    model_id varchar(200) primary key,
    strategy varchar(16) not null default 'adaptive'
        check (strategy in ('ordered', 'weighted', 'adaptive', 'round_robin', 'least_busy')),
    priority_mode varchar(16) not null default 'hard'
        check (priority_mode in ('hard', 'soft')),
    top_k integer not null default 0 check (top_k between 0 and 100),
    revision bigint not null default 0 check (revision >= 0),
    updated_at bigint not null
);

alter table model_routing_settings
    add column scheduler_enabled boolean not null default true,
    add column default_strategy varchar(16) not null default 'adaptive'
        check (default_strategy in ('ordered', 'weighted', 'adaptive', 'round_robin', 'least_busy')),
    add column default_priority_mode varchar(16) not null default 'hard'
        check (default_priority_mode in ('hard', 'soft'));
