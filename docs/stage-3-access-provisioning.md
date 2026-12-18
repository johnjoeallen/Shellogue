# Stage 3 design: access requests, approval and provisioning

Status: proposed, for discussion before any code. Builds on ADR 0002 (credential method) and ADR 0003 (signer separation), and replaces the temporary ADR 0005 key handling.

## Why

Today an administrator can grant a user an account on a host from the host page, and Shellogue holds that user's private key, encrypted with the application secret (ADR 0005). That is a start, but it has gaps that matter for a product whose job is controlled privileged access:

- A grant is one person's decision, with no request, no reason, no second pair of eyes and no end date.
- The web app holds the keys and the application secret, so a compromised web app can use every user's access.
- Nothing proves access was removed from the host. Removing a grant row does not touch the host.
- There is no way to answer "who can reach what, why, and until when".

Stage 3 closes these. It is the riskiest part of the product, so it is designed on its own and built before anything else depends on it.

## Goals and non-goals

Goals:
1. A user **requests** access to a host account, with a reason and a duration.
2. A **different** administrator approves that exact request. Hosts marked production need two approvers.
3. The approval is **cryptographically bound** to the request, and a separate **signer** process only issues access for a request that carries a valid approval. A compromised web app cannot create access for itself.
4. Access is **time-limited** and, as far as possible, **enforced by the host**, not by Shellogue remembering to clean up.
5. **Block** (immediate, reversible), **revoke** (remove the access) and **delete** (forget the grant) are three different operations, and delete is only possible once removal is confirmed.
6. Every step is audited, and an **access review page** answers who has what, why, until when, and when it was last used.

Non-goals: session recording, vaulting or rotating existing shared accounts, directory sync and SSO, non-SSH targets, and approval by e-mail or chat. Each is a separate decision.

## Decisions to make first

These are the open questions in the plan. The design below assumes the recommended answer to each, and says what changes if the answer differs.

| # | Question | Recommendation | If not |
| --- | --- | --- | --- |
| 1 | Credential method | **SSH certificates** from a CA held by the signer, valid for minutes to hours, with targets trusting the CA | `authorized_keys` push through a restricted provisioner: needs a remote install, verify and remove step, and a retry queue. See "Fallback" |
| 2 | Approvers for production | Two approvers on hosts marked production, one elsewhere | One everywhere: simpler, weaker |
| 3 | Signer unlock | Hardware token or KMS if available, else an admin-entered passphrase at start-up | The signer cannot restart unattended |
| 4 | Signer language | Java, matching the application, unless the signer is to be reviewed by people who do not read Java | Rust gives a smaller, separately built binary at the cost of a second toolchain |
| 5 | Tenancy | Single tenant | Multi-tenancy changes every query here: grants, approvers and the CA would need a tenant |
| 6 | Where the web app may run | Not on a host that exposes a container runtime socket to other workloads | The signer's separation is weakened |

Passkeys (Stage 1) are a hard dependency of the approval step, because the approval is a WebAuthn assertion. Until they exist an interim approval is possible (see "Phasing"), but it is a weaker guarantee and is labelled as such.

## Components

```
Browser ──► Web app ──► Database
               │
               └──(unix socket, request + approvals)──► Signer ──► CA key
                                                          │
                                   short-lived certificate│
               ┌──────────────────────────────────────────┘
               ▼
       SSH session to the target, trusting the CA
```

**Web app.** Takes requests, shows them to approvers, relays the approver's signed assertion, asks the signer for a certificate when a session starts, and uses it. It holds no CA key, no user private keys and no signing capability. It can deny service and can ask for things, nothing more.

**Signer.** A separate process under its own user, reachable only through its own socket (no network route). It holds the CA private key and the **approval verification keys** (each approver's passkey public key, copied in when the credential is registered by someone with a fresh assertion). It never returns a private key. It issues a certificate only if every check below passes, and it keeps its own append-only log of what it signed.

**Target host.** Trusts the CA with `TrustedUserCAKeys`, and maps certificate principals to accounts (`AuthorizedPrincipalsFile` or a principal equal to the account name). A one-time setup per host, done by the administrator who registers it. Shellogue shows the exact lines to add and checks them (see "Host onboarding").

**Database.** Requests, approvals, grants and their states, and the audit log. It is **not trusted for policy**: the signer re-checks everything from the signed material, so a tampered row cannot create access.

## The request

A request names exactly:

| Field | Notes |
| --- | --- |
| `requester` | the user, from the authenticated session |
| `host` | a host in the inventory, by id |
| `account` | one of that host's allowed accounts. `root` is denied by default, and is only requestable if the host's allowlist includes it |
| `reason` | free text, required, shown to approvers and kept in the audit log |
| `duration` | at most the host's maximum, for example 1 hour to 7 days |
| `not_before` | optional, for scheduled access |
| `nonce` and `created_at` | so a request cannot be replayed |

The request is serialised in a canonical form and hashed (SHA-256). **That hash is what is approved.** Changing any field changes the hash, so an approval can never be reused for a different request.

A user may have only a limited number of open requests, and the requester cannot approve their own (see "Separation of duties").

## The approval

1. An approver opens the request and sees all of the fields above, plus what the requester already has, and the host's risk label.
2. **Approve** triggers a WebAuthn assertion whose **challenge is the request hash** (together with the approver's identity and a server timestamp). User verification is required, so a stolen unlocked session is not enough.
3. The web app stores the assertion, and does not interpret it. It is only a courier.
4. For a production host a second, different approver repeats this. Both assertions are bound to the same hash.
5. **Reject** records a reason and ends the request.

The signer checks, at the moment of issuing a certificate (not at approval time):

- the request hash matches the request it is handed (recomputed, not trusted);
- the required number of assertions are present, each valid for that hash under a registered key of an **active administrator**, each from a **different** person, none of them the requester;
- the approvals are recent enough (they expire if the grant is not used soon);
- the grant is **not blocked or revoked** (the signer keeps its own list of blocked grants, pushed by the web app but never trusted to remove a block, only to add one);
- the host and account are still in the policy the signer holds for allowed accounts (so a web app that adds `root` to the database cannot make the signer issue for `root`; see "Policy the signer keeps").

If any check fails, the signer refuses and logs why. These refusals are the main negative tests.

## Grants and states

A grant is the (user, host, account) triple with a lifecycle, as in the Stage 2 data model:

```
requested ──► approved ──► active ──► expired
    │            │           │  ▲         
    ▼            ▼           ▼  │         
 rejected     cancelled    blocked        
                             │            
                             ▼            
                       revoke-pending ──► revoked ──► deleted
                             │
                             ▼
                          failed (alerts, retry queue)
```

- **requested → approved:** the required approvals are in. No access yet.
- **approved → active:** a session starts, or the grant's start time arrives. With certificates there is no deployment step: "active" means the signer will issue.
- **active → expired:** the duration ended. Certificates were already short-lived, so nothing remains to remove.
- **blocked:** immediate and reversible. Live sessions and sockets are closed, monitors stopped, pending approvals voided, and the signer is told to refuse. Unblocking returns it to the state it was in.
- **revoke:** access is removed for good. With certificates this means the signer refuses and the grant ends. On the fallback method it also means removing the key from the host.
- **revoke-pending:** removal was asked for but not confirmed (for example the host is unreachable). It is retried, alerted on, and shown prominently. **A grant in this state cannot be deleted.**
- **deleted:** the row is forgotten for operational purposes after revocation is confirmed. The audit log keeps the history.

## What happens when a session starts

1. The user opens a chat on a host, or a terminal.
2. The web app finds an **active** grant for that (user, host, account) and asks the signer for a certificate, passing the request and its approvals.
3. The signer verifies as above, generates an ephemeral key pair for this session, and returns a certificate (and only the certificate and the ephemeral private key for that one connection; the CA key never leaves). The certificate carries the principal, an expiry of minutes (renewed while the session is within the grant), a `source-address` of the Shellogue gateway, and a key id naming the grant and requester, which shows in the target's own auth log.
4. The web app connects with it. The ephemeral key is held in memory only for the connection.

A session is not cut off when its certificate expires (SSH authenticates once), so the web app also **ends sessions when the grant ends or is blocked**. That is the part that depends on Shellogue, which is why block closes sockets immediately and why certificates are kept short: a session that Shellogue failed to close can still not be reopened.

## Host onboarding

Registering a host already pins its host key. Stage 3 adds a one-time step and a check:

1. Shellogue shows the administrator the exact lines to add on the target: the CA public key in `TrustedUserCAKeys`, and the principals setting. 
2. **Verify**: Shellogue asks the signer for a test certificate for a harmless probe principal and tries to connect, to confirm the host trusts the CA and that password authentication is not what let it in.
3. Only then is the host marked ready for requests.

Verification is repeated on demand and after the host key changes.

## Block, revoke, delete

| Operation | Who | Effect | Reversible |
| --- | --- | --- | --- |
| **Block** | any administrator (a single one, quickly) | end sessions and sockets now, stop monitors, void pending approvals, signer refuses | yes (unblock, with the grant returning to its previous state) |
| **Revoke** | an administrator | access removed for good; state `revoked`, or `revoke-pending` if removal is unconfirmed | no |
| **Delete** | an administrator | forget the grant, allowed only from `revoked` | no (audit history stays) |

Block is deliberately easy and fast, since it is the emergency button. Unblock, revoke and delete are not.

## Separation of duties and recovery

- Nobody approves their own request, including administrators.
- Two approvers on production hosts must be two different people.
- Granting yourself something through the database is useless, because the signer does not trust it.
- The first administrator exists before any approver does, so approval has a **bootstrap rule**: while only one administrator exists, requests for them are approved through the local CLI with a logged reason, and Shellogue shows a standing warning that a second administrator should be created. Once two exist the CLI path closes.
- Losing every approver's passkey is recovered through the local CLI, as in Stage 1, never through the web.

## Audit

Every state change writes an audit event: request created, approved (with approver and assertion id), rejected, certificate issued (grant id, key id, expiry), session started and ended, blocked, unblocked, revoked, delete refused, signer refusal (with the reason). Nothing logs private keys, assertions in full, passwords or tokens. The signer writes its own log, which the web app cannot edit.

## The access review page

For administrators: every active and pending grant with the requester, host, account, reason, approver(s), start and end, **last used**, and what is about to expire. From it an administrator can block, revoke or ask for a renewal. A periodic review (for example monthly) lists grants unused for a set time so they can be ended. This is the evidence auditors ask for, and costs little once the states above exist.

## Policy the signer keeps

The signer keeps its own small policy, signed or entered by an administrator with a fresh assertion, so the database cannot widen it:

- which hosts exist and which accounts each may be requested for, and whether the host is production;
- the maximum duration per host;
- the list of active administrators' verification keys, and how many approvers production needs.

Changing this policy is itself an approved operation, audited, and visible on the review page.

## Fallback: provisioner instead of certificates

If certificates cannot be used (a target that cannot trust a CA), access is pushed to `authorized_keys` through a restricted provisioner account on the target that runs a fixed-argument script, never a general root credential. The grant then also needs states `deploying` and verification after apply, key removal on revoke, a retry queue for unreachable hosts, and `from=` binding. It works, but revoke is harder (an unreachable host stays `revoke-pending`) and expiry depends on Shellogue cleaning up, which is why certificates are recommended.

## Migration from today

- Existing `host_access` rows become grants in state `active` with a recorded "migrated" approval and an end date chosen by the administrator at migration, so nothing is silently permanent.
- Existing per-user keys in `user_host_key` (private key held by the web app) are retired once certificates are working. Until then ADR 0005 stays and is marked temporary.
- The demo sandbox bypass (granting access to demo hosts without approval) stays limited to hosts of kind `DEMO` and never reaches the signer's production policy.

## Phasing

Each phase is shippable and tested on its own.

1. **Data model and request workflow, no signer yet.** Requests, states, reasons, durations, a single approver who is not the requester, block and revoke, audit, and the access review page. Approval is an interim confirmation, clearly labelled as not cryptographically bound. This already fixes "no request, no second pair of eyes, no end date, no review".
2. **The signer and certificates.** A separate process, the CA, host onboarding and verification, certificate issue per session, removal of the web app's private keys.
3. **Bound approvals.** Needs Stage 1 passkeys: assertions over the request hash, verified by the signer, with two approvers for production.
4. **Hardening.** The signer's own policy and log, expiry and renewal behaviour, revoke retry and alerts, and the external review the plan calls for.

## Exit gate

An automated end-to-end test runs request, approve, active, block, revoke and delete against the SSH test harness, including:

- an unreachable target (the grant stays `revoke-pending` and cannot be deleted);
- an approver who is also the requester (refused);
- a tampered request, with any field changed after approval (refused by the signer);
- a signer asked for a certificate without approval, with one approval where two are needed, with an expired approval, or for a blocked grant (each refused);
- a database row edited to add an account or extend a duration (the signer refuses);
- a certificate used after its grant is blocked (the live session is closed and a new one cannot be opened);
- a host that trusts the CA still refusing password login.

## Threat model additions

Stage 3 adds the signer as a trust boundary and a second way to reach a host (a certificate). `docs/threat-model.md` is updated with:

| Attack | Defence |
| --- | --- |
| Compromised web app mints itself access | The signer verifies approvals from the signed request and holds the CA key |
| Replayed or altered approval | The approval is over the request hash and carries a nonce and expiry |
| Approver approves their own request | Refused by the signer, not only the application |
| Database edited to widen a grant | The signer keeps its own policy for accounts, durations and approvers |
| Stolen certificate | Minutes of lifetime, a `source-address` bound to the gateway, one key per session |
| Unreachable host after revoke | `revoke-pending`, retried and alerted, not deletable |
| Lost signer or CA key | Documented backup and restore, and a way to rotate the CA across hosts |

## Open questions for you

1. Certificates (recommended), or the provisioner fallback as the first implementation?
2. Which hosts count as production, and is "two approvers" required from the start?
3. How should the signer be unlocked at start-up on your deployment?
4. Java for the signer, or Rust?
5. Is phase 1 (workflow without the signer) worth shipping first, or should phases 1 to 3 land together?
