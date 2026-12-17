# ADR 0006: Audit log, sign-in throttling and emailed links

Status: accepted. Date: 2026-12-17.

## Context

Shellogue runs commands on real servers and is exposed on a public URL. It kept no record of who did what, did
nothing about password guessing, and had no way back in for a forgotten password except resetting the database.

## Decisions

**Audit log.** One table, `audit_event`: time, actor, action, target, detail, address, the previous row's hash and its
own. The hash covers the previous hash and all the fields, so removing or altering a row breaks the chain from there.
Triggers make UPDATE, DELETE and TRUNCATE fail for every database role, the application's included. Writers take an
advisory lock so the chain has one order. A row is written in its own transaction so it survives a rollback of the
action. `/admin/audit` shows the newest events and re-verifies the whole chain on each view.

- Commands are logged before they run, and a failed audit write stops the command (fail closed). Sign-in and similar
  paths log quietly instead, so a logging fault cannot lock everyone out.
- Detail is limited to 4000 characters. Passwords, private keys and tokens are never logged. The command text is, as
  typed: while commands are restricted to a short safe list this holds nothing sensitive. When free-form commands and
  prompts arrive, input at no-echo prompts must not be recorded.
- Not done yet: an insert-only database role (the triggers already stop changes by the application), shipping rows off
  the host, and retention. Someone with database superuser rights can still disable the triggers; the broken chain
  is how that would be noticed, not prevented.

**Throttling.** Failed sign-ins are counted in memory per account and per address (sliding window). The account key
is the account the typed name or email resolves to, and unknown names are counted exactly like real ones, so
responses do not reveal which accounts exist. At the limit, sign-in is refused before the password is checked. The
address comes from the first `X-Forwarded-For` entry when present, which a client can forge, so it only feeds the
per-address limit and logging, never the per-account one. State is lost on restart, which is acceptable for a single
instance. A lock-out can be used to annoy a known user, which is why the emailed sign-in link (proof of the mailbox)
clears it.

**Emailed links.** A table of hashed, single-use, expiring tokens, with two purposes: sign in, and choose a new password.
The response to a request is identical for existing and unknown accounts, mail goes out on a background thread so
timing is not a signal, and requests are limited per address and per account. Opening a link only checks it; a button
press uses it up, so mail scanners that fetch links do not burn it. The host in a link comes from the request's
`Origin` only if it matches the allow-list (`SHELLOGUE_ALLOWED_ORIGINS`), otherwise `SHELLOGUE_PUBLIC_URL`, so a forged
header cannot point a mailed link at another site. Pages carrying a token send no Referer. SMTP is configured like the
other Ignition apps: host and port in `.env`, credentials as Ignition secrets.

- A reset does not end sessions that are already signed in (there is no session registry yet).
- The default `admin` has no email address until its first login, so it cannot use links before then.
