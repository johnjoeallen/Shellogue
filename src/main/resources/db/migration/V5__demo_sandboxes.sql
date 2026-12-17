-- Demo sandboxes (ADR 0007). A host is MANAGED (registered by an administrator) or DEMO (created by the demo sandbox
-- service). Approval logic branches on this column and on nothing else. A demo user may only use DEMO hosts.
alter table host add column kind varchar(10) not null default 'MANAGED' check (kind in ('MANAGED', 'DEMO'));
alter table app_user add column demo boolean not null default false;

-- One row per sandbox a visitor has been given; the container itself lives on the sandbox VM and may be gone.
create table demo_sandbox (
    user_id    uuid        not null references app_user(id) on delete cascade,
    image_key  varchar(20) not null,
    host_id    uuid        not null references host(id) on delete cascade,
    created_at timestamptz not null default now(),
    last_used  timestamptz not null default now(),
    primary key (user_id, image_key)
);

-- Keys Shellogue itself holds (not any person's). 'sandbox-control' reaches the sandbox VM's forced command.
-- Private keys are encrypted at rest like the others (ADR 0005, temporary).
create table service_key (
    name        text        primary key,
    public_key  text        not null,
    private_key text        not null,
    created_at  timestamptz not null default now()
);
