# Feature: demo sandbox machines

Status: built for development (plan stage 4A); see [Running a demo](running-a-demo.md). Off by default. Revised 2026-12-17: sandboxes run
in rootless Podman on a dedicated virtual machine, driven through a forced-command wrapper, instead of a Docker-in-Docker
daemon the web app controls (see [ADR 0007](adr/0007-demo-sandboxes.md)).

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
- Sandboxes run in **rootless Podman on a dedicated virtual machine** (the "sandbox VM"), which can be a KVM guest on
  the dev machine or on the server. Shellogue never holds a container runtime socket or Docker API credential. It holds
  one SSH key that can run exactly one forced command on the sandbox VM.

## Requirements

### 1. Demo images

- A `demo-images/` directory with one parameterised Containerfile: `ARG BASE`.
- Supported bases: `debian:trixie-slim` (Debian 13), `ubuntu:24.04` and `rockylinux:9` (Rocky Linux 9, the Red Hat family).
  The Containerfile installs with `apt` or `dnf`, whichever the base has. Another distribution in either family is one
  line in `build.sh`, one image name in the wrapper's table and one entry in `shellogue.demo.images`.
- Contents: `openssh-server`, `sudo`, `ca-certificates`, `curl`, `less`, `nano`, `procps`, `iputils-ping`, `iproute2`, and a
  non-root `demo` user with passwordless sudo.
- **Manual pages.** Container base images strip them. The Containerfile removes the rule that excludes documentation,
  installs `man-db` and the Linux man-pages, and reinstalls the everyday packages (coreutils, findutils, util-linux,
  procps, iproute, bash and the like) so `man ls`, `man df` and Shellogue's `/man` work. Ubuntu's image replaces `man`
  with a note that the system is minimised, which is put back. Info manuals are not installed, so `/info` reports that
  the host has none.
- sshd configuration: key authentication only, no passwords, no root login, `AllowUsers demo`.
- Entrypoint: run `ssh-keygen -A`, write `$DEMO_PUBKEY` to `/home/demo/.ssh/authorized_keys` (correct ownership and
  mode), then `exec sshd -D -e`.
- A script builds the tagged images on the sandbox VM (`shellogue-demo:debian13`, `:ubuntu24`, `:rocky9`).

### 2. The sandbox VM

- A `demo-vm/` directory with a cloud-init file and a setup script that turn a Debian 13 cloud image into the sandbox VM:
  rootless Podman for a dedicated unprivileged user `sandbox` (lingering enabled), subordinate uid and gid ranges,
  cgroup v2 controllers delegated to that user (`cpu cpuset io memory pids`, or the limits are silently ignored),
  `net.ipv4.ping_group_range` set so `ping` works in a container, the wrapper from section 3, and a systemd timer that
  runs `reap`.
- Isolation: the VM has no route to anything except Shellogue. On the dev machine it is plain QEMU/KVM with user-mode
  networking and `restrict=yes` (no libvirt, no root, no bridge), reachable only on the host's loopback; on the server,
  an isolated bridge plus firewall rules so the guest cannot reach the host's other services or the platform's control
  plane.
- No egress for sandboxes by default: an nftables rule drops new outbound connections made by the `sandbox` user
  (rootless networking originates from that user's processes), so containers cannot reach the VM's network or the
  internet. An optional allowance for one package proxy for `apt`.
- Sized for the container cap (about 256 MB each, so 8 GB and 4 vCPUs for 20).
- The VM is disposable: rebuilding it from the cloud-init file is the recovery story.

### 3. The wrapper and DemoSandboxService

- `shellogue-sandbox` on the VM is the only thing Shellogue's control key may run. In `authorized_keys` that key is
  restricted to it (`command="…",restrict`), and the wrapper reads `SSH_ORIGINAL_COMMAND`. Commands:
  - `create <userId> <imageKey> <base64 public key>`: creates and starts the container
    `shellogue-demo-<userId>-<imageKey>` (or reuses it), passing the public key as `DEMO_PUBKEY`, publishes its sshd on a
    free port in the configured range bound to the VM's private address, and prints the port and the container's ed25519
    host key. Refuses at the container cap with a friendly error.
  - `destroy <userId> <imageKey>`, `list`, and `reap` (removes labelled containers older than the absolute lifetime).
- `demo-vm/vm.sh update` replaces the wrapper in a running VM through a root-owned installer (`/usr/local/sbin/shellogue-install-wrapper`, the only sudo rule the `sandbox` account has; it reads the script from stdin and checks that it is a bash script that parses). The control key is restricted to the wrapper and cannot reach it.
- The wrapper validates every argument against a strict pattern, takes image keys from its own fixed table (never a
  name or path from the caller), and always applies the hardened options in section 5. The caller cannot choose any
  container option.
- `DemoSandboxService` in Shellogue uses the existing SSH client to run these commands. No new dependency.
- `provision(userId, imageKey)`: runs `create`, then creates or updates the user's host record (address is the sandbox
  VM, port is the allocated one, account `demo`, granted without approval, flagged as a demo host) and pins the host key
  the wrapper returned. That key arrives over the already-authenticated control channel, so there is no trust on first use.
- `destroy`, and idle handling: Shellogue knows when a sandbox has no active session, so it destroys sandboxes idle longer
  than the TTL (default 30 minutes). The VM's own timer enforces the absolute lifetime (default 4 hours) whatever
  Shellogue does. Host records stay, and the next connect reprovisions.
- On connect to a demo host whose container is gone, provision transparently, wait for sshd (retry with backoff, short
  timeout), then connect.

### 4. Approval bypass

- Demo hosts skip the administrator approval workflow, but only those created by `DemoSandboxService`.
- An explicit `kind = DEMO | MANAGED` field on the host. Approval logic branches on that field, never on naming or host
  patterns.
- The bypass must be impossible to trigger through the normal "add host" API or UI.

### 5. Container hardening (applied by the wrapper, configurable on the VM)

- Rootless Podman, so container root is an unprivileged user on the VM, with `--userns=auto` so each container gets its
  own uid range and cannot touch another's files even after an escape.
- No Docker or Podman socket exists for Shellogue to reach, and none is mounted into containers.
- Limits: memory 256m, 0.5 CPU, pids limit 128.
- Capabilities: drop ALL, add back only `SETUID`, `SETGID`, `SYS_CHROOT`, `CHOWN`, `DAC_OVERRIDE`, `AUDIT_WRITE`
  (a starting point to be verified by running sshd and sudo under it).
- `/tmp` and `/home/demo` as tmpfs, so a restart gives a clean state. `/srv/data`, `/var/log` and `/opt/backups` are small tmpfs mounts too, filled to roughly 38%, 82% and 91% at start so that `df -hl` has something to draw. The image's `files/` folder (a README with a table and an embedded picture, `servers.csv`, `metrics.json`) is copied into the home folder at every start, for `cat` to show as a document, a table and a tree.
- Published ports bound to the VM's private address only, from a configured range; no other ports.
- Every container is labelled `shellogue.demo=true`, `shellogue.demo.user=<id>` and with its creation time. The reaper
  touches only labelled containers.
- A cap on concurrent containers (default 20), enforced in the wrapper.

### 6. User experience

- A "Demo machines" section on the host list (or a first-login prompt for demo users) with one button per configured
  image: "Debian 13", "Ubuntu 24.04", "Rocky Linux 9".
- Clicking it provisions if needed and opens the shell, showing a short "starting your sandbox…" state meanwhile.
- A "Reset sandbox" action that does destroy then provision.
- Demo hosts are labelled as temporary and reset automatically after idle time.

### 7. Configuration

Under `shellogue.demo`:

```yaml
shellogue:
  demo:
    enabled: false
    sandbox-host: 127.0.0.1           # the sandbox VM's address (loopback with the dev QEMU setup)
    control-port: 2200
    control-user: sandbox             # its key is restricted to the forced command
    control-host-key: ""              # the VM's pinned SSH host key (vm.sh host-key)
    idle-ttl: 30m
    images: "debian13:Debian 13,ubuntu24:Ubuntu 24.04,rocky9:Rocky Linux 9"
```

The container limits, the port range, the cap on containers and the absolute lifetime are not Shellogue settings: they
live on the VM in `/etc/shellogue-sandbox.conf`, owned by root, so a compromised web app cannot change them.

The control key is generated and held by Shellogue like the administrator's key (the temporary arrangement in
[ADR 0005](adr/0005-temporary-ssh-credentials.md)); its public half is shown for installing on the VM, and the control
host's key is pinned like any host. When `enabled` is false, none of this is exposed.

### 8. Tests

- Unit tests for the approval-bypass rules, including that `MANAGED` hosts never bypass.
- Wrapper tests against a stub `podman` that records its arguments: the hardened options are always present, and every
  malformed or unknown argument is refused with nothing started.
- An opt-in integration test against a real sandbox VM (skipped unless one is configured) that provisions a Debian
  sandbox, connects over SSH with the generated key, runs `cat /etc/os-release`, then destroys it.
- A test that the reaper removes only labelled containers past the lifetime.

### 9. Docs

A "Running a demo" page: building the sandbox VM on the dev machine or the server, enabling `shellogue.demo`, installing
the control key, the security model above, and how to add a distribution.

## Constraints

- Do not weaken the production approval workflow or key model.
- Do not add new authentication mechanisms. Use the existing Shellogue sign-in.
- Keep it small: one service, one wrapper, one configuration block, one image build, one UI section.
- No new dependency. (The earlier design needed `docker-java`; this one reuses the SSH client.)

## Deliverable

The implementation, then a summary of what changed, how to run the demo locally against a VM on the dev machine, and any
security trade-offs made.

## How this maps onto what exists today

- **Terms.** The code calls them hosts, not machines, and a grant is a (user, host, account) triple, so "machine status
  `APPROVED`" becomes a grant created by the service. `kind` is a new column on `host`.
- **Approval workflow.** Today an administrator grants access directly; the request and approval flow is plan stage 3.
  Until then the bypass means "`DemoSandboxService` creates the grant itself", and the admin grant endpoints must refuse
  to create or modify a `DEMO` host or its grants. Once stage 3 exists the bypass branches on `kind` there.
- **Same pattern as the management account.** The wrapper is the sandbox equivalent of `shellogue-authkeys`: one fixed
  command behind a restricted key, validated arguments, nothing the caller can widen.
- **Sign-in.** Sign-in is a password today; passkeys are stage 1. Which users count as demo users (a role, a flag, or
  anyone signed in) is undecided.
- **Pinned host key.** A recreated container generates a new host key, so the service re-pins it on every provision from
  the wrapper's output, as an action by the service and never by a user.
- **Egress policy.** Sandboxes are at a private address (the sandbox VM). The service registers each host so it passes
  the egress policy.
- **Command list.** Commands are no longer restricted by default, so a sandbox is a usable shell; terminal mode and slash
  commands are still to come.
- **Build tool.** Maven, Spring Boot 4.2.0, Java 25. No new dependency.
- **Capabilities.** To be verified under rootless Podman by running sshd and sudo; `no-new-privileges` cannot be used
  while `demo` needs `sudo`. `userns=auto` may need a larger subordinate uid range on the VM.
- **Idle.** "No active Shellogue session" uses the existing shell session registry and its idle reaper.
