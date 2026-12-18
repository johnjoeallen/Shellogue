# Shellogue: staged build plan

2026-12-16 · progress updated 2026-12-17

## Approach

Build the security-critical core first and the visible features after it: Stages 0 to 3 produce no shell at all, and Stage 4 delivers the first usable release. Shellogue is remote code execution as a service, so access control, the signer and the audit trail are far cheaper to build in than to retrofit.

- **Order:** identity, then host inventory and trust, then the signer and approvals, then the shell, then visualisation, monitoring and files, then multi-host, then optional AI, then hardening. AI comes last because it consumes everything else.
- **First usable release:** the end of Stage 4. A passkey-authenticated user requests access to a host, an admin approves it, and the user works in a persistent conversational shell. Everything after that adds capability to something already safe.
- **Decisions already made:** Shellogue holds a per-user, per-host key generated server-side (the user does not upload keys); users sign in with passkeys; the signer is a separate process from the web app; hosts are admin-registered; block, revoke and delete are three different operations.
- **Sizes** are relative effort: S is days, M is a couple of weeks, L is a month or more, for one developer working alone.

## Where we are (2026-12-17)

The build did not follow the order above. The user interface came first (a simulated prototype), then real shells, then the pieces around them, with **temporary arrangements standing in for Stages 1 and 3** so there was something to use. The plan's order still describes what must exist before this is run for real, and the gaps below are the work that remains for that.

| Stage | State | What exists | What is missing |
| --- | --- | --- | --- |
| 0 | Done | Threat model, ADRs 0001 to 0008, repo, Docker-based OpenSSH test harness (`harness/target-host`), Forgejo workflows for CI, releases and per-PR previews | Dependency scanning not added (CI is green on the Forgejo runner, with a secret scan) |
| 1 | Partial, temporary | Accounts with bcrypt passwords and a forced change at first login; a default `admin` account created only when there are none (ADR 0004); sessions, CSRF, strict headers; sign-in throttling per account and per address; **append-only hash-chained audit log** with a viewer; **forgot password and emailed sign-in links**; admin user management | **Passkeys**, the local-CLI bootstrap (the default admin replaces it for now), two credentials per admin, second-admin recovery with a delay, sessions ended on password reset, an insert-only database role and off-host shipping of the audit log |
| 2 | Mostly done | Admin-registered hosts with a per-host allowlist of accounts (root refused), host keys pinned by an administrator with an explicit re-pin, egress policy (loopback, link-local and metadata ranges refused), per-user grants to a specific account | The grant state machine (`requested`, `approved`, `deploying` and so on); the checks are exercised, but DNS pinning against rebinding is not separately proven |
| 3 | **Not built; replaced by a temporary arrangement** | Per-user, per-host Ed25519 keys generated server-side and stored encrypted under `SHELLOGUE_SECRET` (ADR 0005); an optional management account per host that runs one fixed helper (`shellogue-authkeys`) through sudo, with a downloadable, idempotent setup script; keys can be installed by hand instead | The separate signer process, access requests, a different approver with a fresh assertion, block, revoke-pending and delete, certificates (open question) |
| 4 | Built | Persistent shell per conversation, per-command random markers, streaming over an authenticated WebSocket with an origin allow-list (needed behind the Ignition proxy), interrupt, authorisation re-checked on every message and sockets cut when access is removed, audit before every command, ANSI output handled as text, unrestricted commands by default with an optional safe list (`SHELLOGUE_RESTRICT_COMMANDS`) | Persisted output blocks, execution timeouts, a PTY (so programs that prompt hang until Stop), virtualised rendering for very large output |
| 4A | Built for development; self-service signup on the PR preview | Sandbox VM (`demo-vm/`, with `vm.sh update` to change the wrapper in a running VM and an SSH host key that survives rebuilds), demo images, the forced-command wrapper, `DemoSandboxService`, `host.kind`, demo-user flag, admin page, UI section, **self-service demo accounts by email** (24 hour lifetime, sweeper, limits), real-VM and wrapper tests, Running a demo guide | A bridged VM variant and firewall for a server; a VM the PR preview can reach (it has none, so demo users there cannot start a machine yet) |
| 5 | Partial | `/help` and `/help <topic>`: Shellogue's own help as markdown pages in the panel beside the chat, one per command and concept, with a test that keeps them complete; command registry, completion palette (hidden when a command is typed in full), up and down history, `/render md|json|csv|tsv` and automatic rendering of `cat`, `bat` or `head` on `.md`, `.json`, `.csv`, `.tsv` files (recipe steps `document`, `csv`, `outline`; markdown parsed server-side by commonmark-java into plain data, never HTML), `/man` and `/info` (the host's manual pages and Info nodes in a panel beside the chat, cross-references as links; a fixed command on a separate exec channel, plain names only, audited as `help.view`), `/history` with nested expandable output and "show again", literal-shell escape, `/visual`, `/pin`, `/export`, `/clear` and others, a real terminal (`/terminal`: xterm.js 6.0.0 vendored, a PTY on its own SSH connection, resize, in a frame with its own content security policy), refused in restricted mode, five per user, access checked on every message; commands that need a terminal are offered it before running (known programs), after a failure (learned per host, admin-reviewable) and when they go quiet (8 s); ADR 0008 | Real permissions and aliases per command |
| 6 | Partial | Remote images in markdown (off by default): a Load button per image, `/images` for the last document and `/images on` or `off` for all, fetched by the server with the checks in the threat model; embedded `data:` images; recipes may name a `default` view (table or chart) and users' last Table/Chart choice per recipe is kept server-side (V9), `/visual reset` clears it. A recipe language: JSON files (match a command, a short pipeline of steps, a view) run by a small interpreter on the server with time and size limits, so adding a command is adding a file; built-in recipes for `df`, `free` (units from the flags), `lsblk -J`, `ps` and `ip -j`; the dataset travels with the end of each command; generic bar, ring, table and tree renderers driven by the view; site recipes from a directory; tests with real output; reference in docs/visualisation-recipes.md; offered only when visualisation is on; expandable rows; copy, export CSV and pin as icons, plus a "make live" icon that is only a placeholder (it does nothing yet); retrospective charts on output kept in the page | Make the live button work: re-run the panel's command on a timer and redraw it, with an interval, non-overlapping runs and the same limits as `/watch`; more recipes (`ss`, `docker ps`, `systemctl`, `journalctl`); recipes for output kept on the server (blocks are not stored yet); a recipe check/preview screen; AI-drafted recipes for review (Stage 9) |
| 7 | Partial | Pinning panels to a Dashboard page (the pin icon or `/pin`; pins are kept in the page only), a "make this panel live" button (an image only, no behaviour) and a simulated `/watch` | Real `/watch` on separate channels, pins saved on the server so they survive a reload, live refresh of pinned panels, SFTP |
| 8 | Not started | | |
| 9 | Partial | Advice-only AI assistant: `?` sends a question to any OpenAI-compatible service when the server has a key, address and model, streamed into the panel as it is written, with an AI on/off button and a Context button (chat only: earlier questions and replies; chat + shell: also recent commands and output, redacted, at most 8 KB); the answer is drawn as a document in an AI panel right of the chat (not in the chat's flow) and each suggested command has Copy, Paste and Run (a click confirms, Ctrl or Cmd+click does not; the run is tagged "from AI"); demo accounts get 50 questions, others a rate limit; audited by size, never content | Tools the model can call, delegated execution, approval policies, prompt-injection tests against files and logs, context redaction beyond the common secret shapes |
| 10 | Not started | | |

**Decisions settled since the plan was written**

- **Stack:** Java 25, Spring Boot 4.2.0, Maven, PostgreSQL 16 with Flyway, Apache MINA SSHD 2.20.1 (it covers what is built; certificates, jump hosts and the algorithm list are still unchecked), Spring Security form login, Thymeleaf pages and a **plain HTML, CSS and ES-module frontend with no Node.js and no build step**.
- **Deployment:** Ignition. `.env` is committed and read at the deployed commit, so a PR preview carries its own branch's configuration; secrets (`SHELLOGUE_SECRET`, the SMTP username and password) are Ignition secrets, never in git.
- **Demo sandboxes:** a dedicated VM running rootless Podman, reached only through a forced command, not a Docker-in-Docker daemon (ADR 0007). Demo users are a flag on the account; sandboxes have no network access at all. Plain QEMU with user-mode networking on a development machine.
- **Commands:** unrestricted by default, with the safe list available as a switch. Every command is audited either way.
- **Temporary arrangements to retire:** the default `admin` account (ADR 0004), server-held keys with a management account (ADR 0005), and the `SHELLOGUE_RESET_ADMIN` recovery setting.

**What the build found that the plan did not say**

- Behind the Ignition proxy the WebSocket handshake fails unless the public origins are allow-listed. The same fix is used by the other apps in the zone.
- Without a stable `SHELLOGUE_SECRET` every restart regenerated all keys and silently broke access to every host.
- A server offers several host keys and the SSH client negotiates one. The connector now asks for the type it pinned first; before, a pinned ed25519 key was refused when ECDSA was offered first.
- Rootless containers need every id they use inside a small mapped range. sshd's privilege-separation user, the `ping` sysctl and file ownership all had to be fixed for that (ADR 0007).
- A public demo form is an abuse surface in its own right; the limits on it are part of the design, not an afterthought (see Stage 4A).

**Suggested next steps, in the order I would take them**

0a. Fix the misleading error when `SHELLOGUE_SECRET` changes: stored per-user keys can no longer be decrypted, but the user sees "the host refused the key". Detect it (a key that fails to decrypt) and say so, or refuse to start with a clear message; consider a check value stored with the secret.
0. ~~The terminal view~~ Done (ADR 0008), including several terminals per host account as tabs that survive a page reload (branch `terminal-tabs`), and several named chats per host account with terminals that outlive the chat they were opened from (branch `chat-windows`). Still open there: the caps (4 terminals and 6 chats per host account, 8 terminals per user, 2 of each per demo account) and the 15-minute unattended timeout are untuned starting points; output alone does not count as activity, so a long build in a background terminal is closed after 30 minutes without typing; and whether session recording is ever wanted (it is deliberately off).
1. Passkeys and the local-CLI admin bootstrap, so the temporary admin can go (Stage 1).
2. Persisted output blocks and shell timeouts (Stage 4), since reloading a page currently loses output.
3. The signer and the request-and-approval flow (Stage 3), which also lets the demo bypass branch on `kind` in the real approval code.
4. A reachable sandbox VM for the PR preview, if demos should work there.
5. Real `/watch` and persistent dashboards (Stage 7), then multi-host (Stage 8).

## Stage overview

| Stage | Goal | Size | Acceptance scenarios |
| --- | --- | --- | --- |
| 0 | Decisions, threat model, repo, CI and SSH test harness | S | none (groundwork) |
| 1 | Identity: bootstrap admin, passkeys, sessions, RBAC skeleton, audit log | M | part of I |
| 2 | Host inventory, allowed accounts, pinned host keys, egress policy | M | part of I |
| 3 | Signer, access requests, approval, block, revoke, delete | L | part of I |
| 4 | Persistent conversational shell and streaming (first usable release) | L | A, I |
| 4A | Demo sandbox machines: throwaway Debian, Ubuntu and Rocky Linux containers per demo user (optional, off by default) | M | K |
| 5 | Slash commands, command parsing and traditional terminal mode | M | G |
| 6 | Visualisation: parsers, datasets, native components, retrospective charts | L | B, C |
| 7 | Live monitoring, dashboards and SFTP file transfer | L | F |
| 8 | Multi-host and bulk operations | M | H |
| 9 | Optional AI assistant, tools and approval policies | L | D, E, J |
| 10 | Hardening, operations, documentation and demo environment | M | all |

Scenario letters refer to the acceptance scenarios A to J in the product prompt. Scenario K is added by the demo sandbox feature: a demo user signs in, picks "Debian 13" or "Ubuntu 24.04", and has a working shell within seconds with no administrator action; the sandbox cannot reach anything outside its own network, another user's sandbox, or the Docker daemon; and it is removed after the idle limit and recreated on the next connect.

## Stage 0: decisions and groundwork

Settle the choices that are expensive to reverse, and build the harness every later stage tests against.

- Write a short threat model: trust boundaries (browser, web app, signer, targets, AI provider), what a compromised web app can and cannot reach, and the assumed deployment (single tenant, isolated from other workloads, no container runtime socket).
- Record decisions as short ADRs: stack, SSH library, credential method (certificates or authorized_keys push), deployment topology, how the signer is unlocked.
- Proposed stack, to confirm: Spring Boot and Java matching your other projects, PostgreSQL with Flyway, a maintained SSH client library (Apache MINA SSHD is the candidate), Spring Security or a WebAuthn library for passkeys, and a plain JavaScript frontend (no Node.js, no build step) with vendored xterm.js for terminal mode.
- Repo skeleton, CI with dependency and secret scanning, and a Docker-based SSH test harness: OpenSSH servers with password authentication disabled, a changeable host key, and a certificate-trusting variant.

**Exit gate:** the threat model and ADRs are written, CI is green on an empty app, and the harness can start a target host and reject password login.

## Stage 1: identity foundation

Nobody can reach anything until the application knows who they are, and every action is recorded.

- **Still applies. A temporary default `admin` account exists for development only (ADR 0004); replace it with this.** Bootstrap admin created only through a local CLI or a single-use expiring token, never through a first-visitor setup page. Bootstrap disables itself once an admin exists.
- Passkey login (WebAuthn, user verification required, discoverable credentials), with a password fallback that can be turned off. Admins must register at least two credentials; adding or removing one needs a fresh assertion.
- Sessions with expiry, revocation and rate limiting, CSRF protection, secure cookies, a strict Content Security Policy, and WebSocket origin checks.
- Role-based access control skeleton, with every check made on the server. Protect against deleting or demoting the last admin.
- Audit log: append-only, hash-chained, written through an insert-only database role, with an option to ship records off the host.
- Recovery path: a second admin approves a credential reset, with a delay; for the last admin, the local CLI.

**Exit gate:** an admin can only be created locally, login works with passkeys alone, and tests prove that unauthenticated and under-privileged calls are refused and that audit rows cannot be edited.

## Stage 2: host inventory and trust

Decide which machines exist and which accounts on them can ever be requested, before anyone can request anything.

- Hosts are admin-registered inventory. Users choose from a catalogue and cannot type arbitrary hostnames.
- Each host carries an allowlist of target accounts. `root` is denied by default.
- Host keys are pinned by an admin. A changed key blocks the connection and only an admin can accept the change.
- Network policy: an egress allowlist generated from the inventory, blocks on loopback, link-local and cloud metadata ranges, and DNS resolved once and pinned to defend against rebinding.
- Data model for grants: the (user, host, account) triple with states `requested`, `approved`, `deploying`, `active`, `blocked`, `revoke-pending`, `revoked`, `failed`.

**Exit gate:** tests show a user cannot reach a host that is not in the inventory, cannot request a non-allowlisted account, and that SSRF-style targets are rejected.

## Stage 3: signer and access provisioning

The riskiest component, built before any shell exists so it can be reviewed on its own.

Detailed design: [stage-3-access-provisioning.md](stage-3-access-provisioning.md).

- A separate signer process, running as its own user with no network route from the web app except its own socket. It generates per-user, per-host Ed25519 keys (or acts as an SSH CA issuing short-lived certificates) and never returns private keys.
- The signer enforces policy itself: it signs only for a grant that carries a cryptographically verifiable approval, so a compromised web app cannot mint access.
- Approval flow: the user requests access, a different approver reviews the exact request, and approves with a fresh passkey assertion whose challenge is the hash of that request. Production hosts need two approvers.
- Deployment of access: certificates if chosen in Stage 0, otherwise a restricted provisioner account with a fixed-argument script, never a general root credential. Verify after applying, and add `from=` or `source-address` binding to the gateway.
- Block is immediate and reversible: it ends sessions and sockets, stops monitors and voids pending approvals. Revoke removes the remote access (or stops issuing certificates) with a retry queue and alerts. Delete is allowed only after revocation is confirmed, and an unreachable host leaves the grant in `revoke-pending`, not deleted.

**Exit gate:** an automated end-to-end test runs request, approve, active, block, revoke and delete against the test harness, including an unreachable target, an approver who is also the requester (refused), a tampered request (refused) and a signer asked to sign without approval (refused).

## Stage 4: persistent conversational shell

The first usable release. Keep the interface plain: commands and output blocks, with no visualisation or AI yet.

- One persistent remote shell per conversation, so working directory, environment, aliases and functions persist.
- Command boundaries marked with per-command random nonces generated by the server, never a predictable prompt match. Treat reported exit status as untrusted for audit purposes, since remote output can forge a marker.
- Streaming output over an authenticated WebSocket with backpressure, cancellation, interrupt, execution timeouts and virtualised rendering for large output.
- Authorisation is re-checked on every message, and live sockets are closed when a grant is blocked or a role changes.
- Conversation persistence with metadata (host, user, working directory, start time, duration, exit status, origin). State clearly whether the live shell is still attached; never imply restored history restores remote state.
- Terminal escape sequences and ANSI handled safely, and output never rendered as trusted HTML. Do not record keystrokes or passwords typed at no-echo prompts.

**Exit gate:** scenarios A and I pass against the harness, including a target with password authentication disabled, a changed host key that is blocked, and a block issued mid-command that ends the session.

## Stage 4A: demo sandbox machines

**Status (2026-12-17): built for development, with self-service signup switched on for the PR preview.** The sandbox VM (`demo-vm/`), the images (`demo-images/`), the wrapper, `DemoSandboxService`, the demo-user flag, the `host.kind` bypass rules and the UI section exist, with wrapper, service and real-VM tests passing. Still to do for a server deployment: the bridged VM variant and firewall, and the stage 3 approval flow once it exists (the bypass then branches on `kind` there).

Optional and off by default. It follows Stage 4 because it needs the shell, hosts and per-user keys, and it is how Shellogue is demonstrated before the rest exists. Full requirements: [docs/demo-sandboxes.md](demo-sandboxes.md); decision: ADR 0007.

- A dedicated sandbox VM (a KVM guest on the dev machine or on spitfire, built from a cloud-init file in `demo-vm/`): Debian 13, rootless Podman for an unprivileged user, cgroup v2 limits delegated, no route out except to Shellogue, nftables dropping new outbound connections from that user, a timer that reaps containers past the absolute lifetime.
- A parameterised demo image (`ARG BASE`: `debian:trixie-slim`, `ubuntu:24.04`, `rockylinux:9`; man pages restored) with sshd on key authentication only, a non-root `demo` user with sudo, and an entrypoint that installs `$DEMO_PUBKEY`. Another distribution is a configuration change.
- `shellogue-sandbox`, a forced-command wrapper on the VM (`create`, `destroy`, `list`, `reap`): strict argument validation, images from its own table, always the hardened options (user namespaces, dropped capabilities, 256 MB, 0.5 CPU, 128 processes, tmpfs home, labels, a cap of 20), ports from a fixed range on the VM's private address, and the container's host key in its output.
- `DemoSandboxService` in Shellogue runs the wrapper over the existing SSH client (no new dependency), creates the host and grant, and pins the host key the wrapper returned. It destroys idle sandboxes; the VM enforces the absolute lifetime itself. Transparent reprovision on connect, with backoff while sshd starts.
- `host.kind = DEMO | MANAGED`. The approval bypass branches on that field alone and only for hosts the service created. The add-host API and UI, and the grant endpoints, cannot create or change a `DEMO` host.
- A "Demo machines" section with one button per image, a "starting your sandbox" state and a "Reset sandbox" action; demo hosts labelled temporary.
- Configuration under `shellogue.demo` (disabled by default; nothing is exposed when off). A "Running a demo" page covering building the VM.
- **Self-service demos** (`shellogue.demo.signup`, off by default): anyone asks with an email address; the account exists only once the emailed link is used (a button press, so mail scanners cannot start one); it lasts 24 hours, and the same link signs back in to that demo until it ends, is unusable at that instant, and a sweeper then closes its shells, destroys its sandboxes and deletes it. The answer is the same for every address; an address with a real account gets no mail; an address with a live demo gets a sign-in link, not a second account. Limits per address, per IP and per day. As many demo accounts as wanted, but only 20 machines at once: when all are in use a new demo user is told "we are at capacity" and queued first come first served, and is connected automatically as machines free up. Needs SMTP.

**Exit gate:** scenario K passes. Tests: the bypass rules (a `MANAGED` host never bypasses; a `DEMO` host cannot be created through the normal API); the wrapper against a stub `podman` (hardened options always present, every bad argument refused with nothing started); an opt-in integration test against a real sandbox VM that provisions a Debian sandbox, connects with the generated key, runs `cat /etc/os-release` and destroys it; the reaper removes only labelled containers past the lifetime; the capability list is verified by running sshd and sudo under it. The threat model is updated (done) and re-read before this stage ships.

## Stages 5 to 7: commands, visualisation, monitoring and files

**Stage 5, slash commands and terminal.** A command registry with names, arguments, validation, permissions, completion and aliases, plus the command palette. Parse carefully so `/usr/bin/java`, `find -name 'file?.txt'` and the other legitimate shell inputs run untouched, and provide an explicit escape for literal execution. `/terminal` switches to an xterm.js view of the same shell, handling resize, Vim and Htop, and never lets the conversational layer write into an interactive program. Gate: scenario G.

**Stage 6, visualisation.** A deterministic pipeline: capture, detect the format, parse, normalise into a dataset, select a renderer. Start with adapters for `df`, `free`, `lsblk`, `ps`, `ip -j` and `ss`, then add the rest. Visualisation specs are declarative, schema-validated and carry no functions, so command output can never execute code. Support `/visual` per conversation and retrospective charts on stored output without re-running anything, always keeping the raw output. Gate: scenarios B and C.

**Stage 7, monitoring, dashboards and files.** `/watch` runs on separate SSH channels with non-overlapping executions, resource budgets and retention. Dashboards store the source host, command, refresh interval and chart spec, never credentials. SFTP transfers respect remote permissions, never overwrite silently, and treat previews as untrusted, with size limits and path traversal and symlink tests. Gate: scenario F.

## Stages 8 to 10: multi-host, AI and hardening

**Stage 8, multi-host.** Explicitly scoped commands across host groups, per-host results so one failure never hides another, concurrency limits, and an explicit confirmation naming the hosts and operation for any bulk or destructive action. Gate: scenario H.

**Stage 9, optional AI.** A provider-independent layer that can be disabled entirely, with credentials held server-side and never in model context. Context selection with redaction and size limits. Tools exposed through validated schemas that call the same execution, visualisation and monitoring services a user would, not a second stack. Approval policies (advisory, assisted, delegated) enforced by the application and bound to the exact operation, host, identity and scope, with expiry. The approval screen shows the real command, not the model's description of it. Treat remote output as untrusted, and test prompt injection in files and logs. Gates: scenarios D, E and J.

**Stage 10, hardening and operations.** An external security review or penetration test, load and soak tests with large outputs and concurrent sessions, backup and restore drills for both the database and the signer, health and readiness endpoints, structured logs and metrics, container hardening (non-root, dropped capabilities, no runtime socket), documentation with real screenshots, and a clearly labelled demo environment: the simulated-data prototype, and the sandbox machines from Stage 4A.

## Rules for every stage

- A stage is finished only when its exit gate passes in CI against the SSH test harness, not when the feature appears to work.
- Every state change and every privileged action writes an audit event. Nothing logs private keys, passwords or tokens.
- Update the threat model when a stage adds a trust boundary or a new way to reach a host.
- Each stage adds negative tests: wrong user, wrong role, expired approval, tampered request, blocked grant, unreachable host.
- Secrets come from files, never environment variables or source control, and a blank secret stops the application from starting outside development.
- Add new dependencies only when needed, keep them scanned, and prefer established libraries over writing protocols, cryptography or terminal emulation yourself.
- Do not run Shellogue on a host that also exposes a container runtime socket to other workloads. Stage 4A keeps this rule: sandboxes run on a separate VM and Shellogue holds no runtime credential.

## Open questions

- [ ] Certificates from an SSH CA, or an authorized_keys push through a restricted provisioner? Certificates are my recommendation; they make revoke and delete far simpler.
- [ ] Where does Shellogue run, given it must not share a host with a container runtime socket exposed to other workloads?
- [ ] Single tenant for good, or is multi-tenancy a real requirement later? It changes Stages 1 and 2.
- [ ] Does production need two approvers from the start, or only for selected hosts and accounts?
- [ ] How is the signer unlocked at start-up: a passphrase entered by an admin, a KMS, or a hardware token?
- [ ] Is a Java and Spring Boot backend the right choice, or should the signer be written in Rust? (The web app is Java and Spring Boot. Still open for the signer.)
- [ ] Which SSH library? Apache MINA SSHD 2.20.1 is in use and covers pinned keys, exec channels and shells. Whether it supports certificates and jump hosts is still to be checked.
- [x] Demo sandboxes: built on the dev machine first (plain QEMU, no libvirt). A server variant with an isolated bridge is still to do.
- [x] Demo sandboxes: a demo user is a flag on the account; self-service demos create one automatically.
- [x] Demo sandboxes: fully offline, enforced by the VM's network and a firewall rule.
- [ ] Should the PR preview get a sandbox VM it can reach, or is demo signup there only to try the flow?
- [ ] Is the 24 hour life, the 20 machines and the 200 emails a day the right size for a public demo? Should the queue survive a restart, or move to the database if Shellogue ever runs more than one instance?
- [ ] Should self-service demos stay on the release too, or only on previews?
