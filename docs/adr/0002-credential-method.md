# ADR 0002: credential method

Status: proposed (open question in the plan)

Use an SSH certificate authority held by the signer, issuing short-lived user certificates.
Targets trust the CA via `TrustedUserCAKeys`; nothing is pushed to `authorized_keys`.

Why: revoke becomes "stop issuing", expiry is automatic, and there is no remote file to clean
up on an unreachable host. Cost: each target needs a one-time CA trust setup, and instant
revoke of a live session relies on Shellogue closing it plus short certificate lifetimes.

Fallback: a restricted provisioner account running a fixed-argument script, never a root credential.
