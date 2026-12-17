-- The emailed demo link now keeps working for the life of the demo it started: after the first use it signs in to the same
-- account (this column) instead of being spent, and it dies when that account does.
alter table demo_request add column user_id uuid;
