-- A user's own switches, so they are the same after an update, a new browser or a new sign-in: whether new conversations
-- start with visualisation on, whether the AI assistant is on, and whether it is sent the shell's commands and output
-- ("chat + shell") or only the chat. A null is "never chosen", which lets a default apply (a demo account's context starts on).
create table user_preference (
    user_id    uuid        primary key references app_user (id) on delete cascade,
    visual     boolean,
    ai_on      boolean,
    ai_shell   boolean,
    updated_at timestamptz not null default now()
);
