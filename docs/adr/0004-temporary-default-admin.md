# ADR 0004: temporary default administrator

Status: accepted as a temporary measure

The plan (Stage 1) says the first admin is created only through a local CLI or a single-use expiring
token, never through a first-visitor page, and that bootstrap disables itself once an admin exists.

To get development going before that exists, the app instead creates an `admin` account when there are
no accounts. Its initial password is `admin` (override with `SHELLOGUE_ADMIN_INITIAL_PASSWORD`, or read
it from `SHELLOGUE_ADMIN_PASSWORD_FILE`). The first login must set an email address and a new password
that meets the password policy, so the initial password cannot be kept.

Chosen deliberately for convenience, with the known cost: until the first login, anyone who can reach the
sign-in page can take the account. Ignition deployments have public URLs, so do not leave a fresh
deployment unclaimed.

This is a development convenience, not the Stage 1 design. The Stage 1 rule still applies and replaces it.

- It is created only when there are no accounts at all. An existing account, the default admin included, is never
  replaced, renewed or reset by a restart.
- Switch it off with `SHELLOGUE_DEFAULT_ADMIN=false` (`shellogue.bootstrap.default-admin`).
- Remove `BootstrapService` and the `/admin/users` first-admin path when the local CLI lands, and reset any
  development database.
- Not yet in place from Stage 1: passkeys, login rate limiting, audit log, credential recovery.
- Do not expose a deployment with real access to it while this is on.

- Lost admin password: start once with `SHELLOGUE_RESET_ADMIN=true`. The `admin` account goes back to the initial
  password, is enabled, and must change it at next login (its email is kept). Remove the setting afterwards, because
  while it is on every restart resets the account. This is the only recovery path until the Stage 1 credential
  recovery exists.
