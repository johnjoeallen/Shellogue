# Feature: demo sandbox machines

Status: planned (plan stage 4A). Off by default. Nothing in this document is built yet.

## Goal

Let people try Shellogue. When a demo user logs in they get a throwaway, minimalist Linux container (Debian 13, Ubuntu,
and so on) registered as their host, so they can open a shell straight away with no administrator involved.

## Fit with the existing design

- Keep the existing model: Shellogue generates a per-user, per-host key server-side and connects over SSH. No user key
  upload.
- The sandbox is an ordinary SSH target, using the normal host, key and session code paths. No special-case terminal
  logic.
- The only differences from a normal host are that Shellogue provisions it and the public key is installed without
  administrator approval.
- Shellogue runs with a Docker-in-Docker daemon, and sandbox containers run in that same daemon.

## Requirements

### 1. Demo images

- A `demo-images/` directory with one parameterised Dockerfile: `ARG BASE`.
- Supported bases: `debian:trixie-slim` (Debian 13) and `ubuntu:24.04`. Adding another distribution is a configuration
  change only.
- Contents: `openssh-server`, `sudo`, `ca-certificates`, `curl`, `less`, `nano`, `procps`, `iputils-ping`, and a non-root
  `demo` user with passwordless sudo.
- sshd configuration: key authentication only, no passwords, no root login, `AllowUsers demo`.
- Entrypoint: run `ssh-keygen -A`, write `$DEMO_PUBKEY` to `/home/demo/.ssh/authorized_keys` (correct ownership and
  mode), then `exec sshd -D -e`.
- A script or Maven step builds the tagged images (`shellogue-demo:debian13`, `shellogue-demo:ubuntu24`).

### 2. DemoSandboxService

- Uses `docker-java` against the DinD daemon. The Docker host (TCP or socket) is configurable.
- `provision(userId, imageKey)`:
  - create and start a container named `shellogue-demo-<userId>-<imageKey>`, or reuse it if it is already running;
  - pass the user's per-host public key as `DEMO_PUBKEY`;
  - attach it to the internal network `demo-net`;
  - create or update the user's host record: host is the container name, port 22, account `demo`, granted without
    approval, flagged as a demo host.
- `destroy(userId, imageKey)`: stop and remove the container and mark the host record as needing reprovisioning.
- `reap()`: a scheduled task that removes demo containers idle longer than the configured TTL (default 30 minutes idle,
  4 hours absolute). Idle means no active Shellogue session. Host records stay, and the next connect reprovisions.
- On connect to a demo host whose container is gone, provision transparently, wait for sshd (retry with backoff, short
  timeout), then connect.

### 3. Approval bypass

- Demo hosts skip the administrator approval workflow, but only those created by `DemoSandboxService`.
- An explicit `kind = DEMO | MANAGED` field on the host. Approval logic branches on that field, never on naming or host
  patterns.
- The bypass must be impossible to trigger through the normal "add host" API or UI.

### 4. User experience

- A "Demo machines" section on the host list (or a first-login prompt for demo users) with one button per configured
  image: "Debian 13", "Ubuntu 24.04".
- Clicking it provisions if needed and opens the shell, showing a short "starting your sandbox…" state meanwhile.
- A "Reset sandbox" action that does destroy then provision.
- Demo hosts are labelled as temporary and reset automatically after idle time.

### 5. Container hardening

Applied by default and configurable:

- Network: `demo-net` created as internal, no published ports, reachable only from Shellogue. Optional egress through a
  configurable HTTP proxy for `apt`. Default is no egress.
- Limits: memory 256m, 0.5 CPU, pids limit 128.
- Capabilities: drop ALL, add back only `SETUID`, `SETGID`, `SYS_CHROOT`, `CHOWN`, `DAC_OVERRIDE`, `AUDIT_WRITE`.
- `/tmp` and `/home/demo` as tmpfs, so a restart gives a clean state.
- Never mount the Docker socket into demo containers.
- Every container is labelled `shellogue.demo=true` and `shellogue.demo.user=<id>`. The reaper touches only labelled
  containers.
- A cap on concurrent demo containers (default 20), with a friendly error at the limit.

### 6. Configuration

Under `shellogue.demo`:

```yaml
shellogue:
  demo:
    enabled: false
    docker-host: tcp://dind:2375
    network: demo-net
    idle-ttl: 30m
    max-lifetime: 4h
    max-containers: 20
    egress-proxy: ""
    images:
      debian13: { label: "Debian 13",    image: "shellogue-demo:debian13" }
      ubuntu24: { label: "Ubuntu 24.04", image: "shellogue-demo:ubuntu24" }
```

When `enabled` is false, none of this is exposed.

### 7. Tests

- Unit tests for the approval-bypass rules, including that `MANAGED` hosts never bypass.
- An integration test (Testcontainers or similar) that provisions a Debian sandbox, connects over SSH with the generated
  key, runs `cat /etc/os-release`, then destroys it.
- A test that the reaper removes only labelled, idle containers.

### 8. Docs

A "Running a demo" page covering building the images, enabling `shellogue.demo`, the security model above, and how to
add a distribution.

## Constraints

- Do not weaken the production approval workflow or key model.
- Do not add new authentication mechanisms. Use the existing Shellogue sign-in.
- Keep it small: one service, one configuration block, one image build, one UI section.
- Ask before adding any dependency beyond `docker-java`.

## Deliverable

The implementation, then a summary of what changed, how to run the demo locally with `docker compose`, and any security
trade-offs made.

## How this maps onto what exists today

- **Terms.** The code calls them hosts, not machines, and a grant is a (user, host, account) triple, so "machine
  status `APPROVED`" becomes a grant created by the service. `kind` is a new column on `host`.
- **Approval workflow.** Today an administrator grants access directly; the request and approval flow is plan stage 3.
  Until then the bypass means "`DemoSandboxService` creates the grant itself", and the admin grant endpoints must
  refuse to create or modify a `DEMO` host or its grants. Once stage 3 exists the bypass branches on `kind` there.
- **Sign-in.** Sign-in is a password today; passkeys are stage 1. The feature uses whatever sign-in exists. Which users
  count as "demo users" (a role, a flag, or anyone signed in) is undecided.
- **Key install.** The per-user, per-host key already exists, and `DEMO_PUBKEY` carries its public half into the
  container, so no management account or helper script is needed for demo hosts.
- **Pinned host key.** A recreated container generates a new host key (`ssh-keygen -A`), so the service must re-pin it
  on each provision, as an action by the service, never by a user. Without that a reprovision looks like a changed
  host key and is blocked.
- **Egress policy.** The sandbox is on a private address. The service must register the host so it passes the egress
  policy, and Shellogue's web container must join `demo-net` to reach it.
- **Command list.** The temporary global command restriction (`SHELLOGUE_ALLOWED_COMMANDS`) still applies to demo users
  until slash commands and terminal mode land, so a sandbox is far less useful than it looks until then.
- **Build tool.** Maven, Spring Boot 4.2.0, Java 25. `docker-java` is the one new dependency and needs approval
  before it is added.
- **Capabilities.** The list above is a starting point to be verified by running sshd and sudo under it; `KILL` and
  similar may be needed. `no-new-privileges` cannot be used while the `demo` user needs `sudo`.
- **Idle.** "No active Shellogue session" can use the existing shell session registry and its idle reaper.
- **Daemon trust.** The Docker API is root-equivalent on the daemon's host. See [ADR 0007](adr/0007-demo-sandboxes.md)
  and the threat model for the conditions under which this is acceptable.
