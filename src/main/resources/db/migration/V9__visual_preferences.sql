-- Which view a user last chose for the output of a recipe (Table or Chart), so the next output opens that way.
-- Nothing else is kept: not the command, not the output. Raw is never stored: peeking at raw text once must not
-- turn graphics off for good (the /visual toggle is for that).
create table visual_preference (
    user_id    uuid        not null references app_user (id) on delete cascade,
    recipe     text        not null check (recipe ~ '^[a-z][a-z0-9-]{0,40}$'),
    view       text        not null check (view in ('table', 'chart')),
    updated_at timestamptz not null default now(),
    primary key (user_id, recipe)
);
