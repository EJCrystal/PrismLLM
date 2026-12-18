create table admin_sessions (
    token_hash varchar(64) primary key,
    username varchar(100) not null,
    csrf varchar(128) not null,
    expires_at bigint not null,
    created_at bigint not null
);

create index idx_admin_sessions_username on admin_sessions (username);
create index idx_admin_sessions_expires_at on admin_sessions (expires_at);
