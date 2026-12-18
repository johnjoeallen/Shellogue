-- How many questions a user has put to the AI assistant. Only a demo account is capped over its life, so only it is counted
-- here; everyone else is limited by a rate in memory. Nothing about the questions themselves is stored.
create table ai_usage (
    user_id    uuid        primary key references app_user(id) on delete cascade,
    requests   integer     not null default 0,
    updated_at timestamptz not null default now()
);
