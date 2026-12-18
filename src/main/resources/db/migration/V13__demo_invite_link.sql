-- A demo link an administrator made is kept, so the Users page can copy it again. Only these links (not the emailed ones)
-- have it; it is emptied when the link is revoked, and the row goes a day after the link expires.
alter table demo_request add column link_token text;
