-- Programs seen to need a terminal on a host: a command failed with a message that says so. Only the program's
-- name and the line that showed it are kept, never its arguments. Used to offer the terminal before the next run.
create table terminal_program (
    id         uuid        primary key default gen_random_uuid(),
    host_id    uuid        not null references host (id) on delete cascade,
    program    text        not null check (program ~ '^[A-Za-z0-9._+-]{1,64}$'),
    evidence   text        not null default '',
    hits       integer     not null default 1,
    first_seen timestamptz not null default now(),
    last_seen  timestamptz not null default now(),
    unique (host_id, program)
);
