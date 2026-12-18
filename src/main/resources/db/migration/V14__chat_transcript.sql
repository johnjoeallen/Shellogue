-- What happened in a chat, kept so the chat can be shown again after a restart or a new sign-in (never the live shell).
-- Output is redacted and capped before it is stored. Rows go with their chat, and are removed after the retention period.
create table chat_entry (
    id              bigserial   primary key,
    conversation_id uuid        not null references conversation(id) on delete cascade,
    kind            text        not null check (kind in ('command', 'ai')),
    command         text,
    output          text,
    truncated       boolean     not null default false,
    exit_code       integer,
    cwd             text,
    duration_ms     bigint,
    question        text,
    answer          text,
    commands        text,
    bytes           integer     not null default 0,
    created_at      timestamptz not null default now()
);
create index chat_entry_conversation on chat_entry (conversation_id, id);
create index chat_entry_created on chat_entry (created_at);
