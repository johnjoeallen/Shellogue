-- Self-service demo accounts: an emailed link creates a demo user that lives for a fixed time.
alter table app_user add column expires_at timestamptz;

-- A request for a demo, waiting for its emailed link to be used. The account does not exist until then.
create table demo_request (
    id         uuid        primary key,
    email      text        not null,
    token_hash text        not null unique,
    created_at timestamptz not null default now(),
    expires_at timestamptz not null,
    used_at    timestamptz
);
create index demo_request_email on demo_request (lower(email));
