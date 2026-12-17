-- A host has several allowed target accounts; a grant is (Shellogue user, host, account).
-- A host may name a management account (with sudo) that Shellogue uses to install authorized keys.
alter table host add column management_account text;

create table host_account (
    host_id uuid not null references host(id) on delete cascade,
    account text not null,
    primary key (host_id, account)
);
insert into host_account (host_id, account) select id, account from host;

alter table host_access add column account text;
update host_access a set account = h.account from host h where h.id = a.host_id;
alter table host_access alter column account set not null;
alter table host_access drop constraint host_access_pkey;
alter table host_access add primary key (host_id, user_id, account);
alter table host_access add foreign key (host_id, account) references host_account(host_id, account) on delete cascade;

alter table conversation add column account text;
update conversation c set account = h.account from host h where h.id = c.host_id;
alter table conversation alter column account set not null;

alter table host drop column account;

-- An administrator's own key pair, used to reach a host's management account (ADR 0005, temporary storage).
create table admin_key (
    user_id     uuid        primary key references app_user(id) on delete cascade,
    public_key  text        not null,
    private_key text        not null,
    created_at  timestamptz not null default now()
);
