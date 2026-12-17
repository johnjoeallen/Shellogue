-- Accounts. The bootstrap admin starts with no email; the forced first login sets it.
create table app_user (
    id                   uuid        primary key,
    username             text        not null,
    email                text,
    password_hash        text        not null,
    is_admin             boolean     not null default false,
    enabled              boolean     not null default true,
    must_change_password boolean     not null default true,
    created_at           timestamptz not null default now(),
    password_changed_at  timestamptz
);
create unique index app_user_username_lower on app_user (lower(username));
create unique index app_user_email_lower on app_user (lower(email)) where email is not null;
