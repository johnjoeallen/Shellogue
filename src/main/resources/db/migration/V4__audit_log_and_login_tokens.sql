-- Audit log: append-only and hash-chained. Each row's hash covers the previous row's hash, so removing or editing
-- a row breaks the chain from that point. The triggers refuse UPDATE, DELETE and TRUNCATE for every role, the
-- application's included. (An insert-only database role and shipping rows off the host are still to come.)
create table audit_event (
    seq       bigserial   primary key,
    at        timestamptz not null,
    actor     text        not null,
    action    text        not null,
    target    text        not null default '',
    detail    text        not null default '',
    ip        text        not null default '',
    prev_hash text        not null,
    hash      text        not null
);
create index audit_event_action on audit_event (action);

create function audit_event_append_only() returns trigger language plpgsql as $$
begin
    raise exception 'audit_event is append-only';
end $$;
create trigger audit_event_no_change before update or delete on audit_event
    for each row execute function audit_event_append_only();
create trigger audit_event_no_truncate before truncate on audit_event
    for each statement execute function audit_event_append_only();

-- Single-use, expiring links mailed to an account's address: sign in, or choose a new password.
-- Only a hash of the token is stored.
create table login_token (
    id         uuid        primary key,
    user_id    uuid        not null references app_user (id) on delete cascade,
    purpose    text        not null,
    token_hash text        not null unique,
    created_at timestamptz not null default now(),
    expires_at timestamptz not null,
    used_at    timestamptz
);
create index login_token_user on login_token (user_id, purpose);
