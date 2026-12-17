-- Admin-registered hosts with a pinned host key, who may use them, per-user keys, and conversations.
create table host (
    id                   uuid        primary key,
    name                 text        not null,
    hostname             text        not null,
    port                 integer     not null default 22,
    account              text        not null,
    host_key             text        not null,   -- pinned public key, authorized_keys format
    host_key_fingerprint text        not null,
    created_at           timestamptz not null default now()
);
create unique index host_name_lower on host (lower(name));

create table host_access (
    host_id    uuid        not null references host(id) on delete cascade,
    user_id    uuid        not null references app_user(id) on delete cascade,
    granted_at timestamptz not null default now(),
    primary key (host_id, user_id)
);

-- One key pair per (user, host), generated server-side. The private key is encrypted at rest (ADR 0005, temporary).
create table user_host_key (
    host_id     uuid        not null references host(id) on delete cascade,
    user_id     uuid        not null references app_user(id) on delete cascade,
    public_key  text        not null,
    private_key text        not null,
    created_at  timestamptz not null default now(),
    primary key (host_id, user_id)
);

create table conversation (
    id         uuid        primary key,
    user_id    uuid        not null references app_user(id) on delete cascade,
    host_id    uuid        not null references host(id) on delete cascade,
    title      text        not null,
    created_at timestamptz not null default now()
);
create index conversation_user on conversation (user_id, created_at desc);
