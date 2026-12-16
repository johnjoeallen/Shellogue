# ADR 0003: signer separation, deployment and unlock

Status: proposed (open questions in the plan)

- The signer is a separate process under its own user, reachable only through its own socket,
  and enforces approval policy itself.
- Deployment: single tenant, on a host with no container runtime socket exposed to other workloads.
  (The current Ignition deploy target must be checked against this before Stage 3.)
- Unlock at start-up: undecided between an admin-entered passphrase, a KMS and a hardware token.
- Signer language: undecided (Java matching the app, or Rust).
