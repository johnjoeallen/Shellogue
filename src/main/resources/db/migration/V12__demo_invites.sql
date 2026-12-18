-- Demo links an administrator creates to send to anyone. They are rows of demo_request with no email address: the first
-- press of the link starts one demo, later presses sign in to that same demo until it ends, like the emailed links.
alter table demo_request add column invite boolean not null default false;
alter table demo_request add column note text;
alter table demo_request add column created_by text;
alter table demo_request add column revoked_at timestamptz;
