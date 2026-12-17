# ADR 0007: Demo sandboxes on a dedicated VM, through a forced-command wrapper

Status: accepted and built for development (2026-12-17); see [Running a demo](../running-a-demo.md). Specification: [demo-sandboxes.md](../demo-sandboxes.md).

## Context

To demonstrate Shellogue, a visitor should get a disposable Linux machine without an administrator registering one. The
first design had the web app drive a Docker-in-Docker daemon. That conflicts with the plan and threat model, which say
Shellogue must not sit next to a container runtime socket: the Docker API is root-equivalent on the daemon's machine,
cannot be narrowed to "start only harmless sandboxes", and Docker-in-Docker has to be privileged, so the boundary under
it is weak. A web app compromise would mean control of the daemon.

## Decision

- Sandboxes run in **rootless Podman on a dedicated virtual machine**. The VM can be a KVM guest on the development
  machine or on the server. It has no route to anything but Shellogue, and it is disposable.
- Shellogue holds **no container runtime credential**. It holds one SSH key that may run a single forced command on the VM
  (`shellogue-sandbox create|destroy|list|reap`), the same pattern as the management account's `shellogue-authkeys`
  helper. The wrapper validates all arguments, takes images from its own fixed table, and always applies the hardened
  options, so a compromised web app can ask for a sandbox but cannot start a privileged container, mount anything, or
  choose any option.
- Inside the VM, containers run with rootless user namespaces (`--userns=auto`), dropped capabilities, memory, CPU and
  process limits, tmpfs homes, a cap on the number of containers, and no egress (a firewall rule on the unprivileged user).
  Each sandbox's sshd is published on a port in a fixed range, bound to the VM's private address.
- Sandboxes are ordinary SSH targets reached through the normal host, key and session code. The only special case is how
  access is granted: `host.kind = DEMO`, set by `DemoSandboxService`, and approval logic branches on that field and
  nothing else. The normal add-host API and UI cannot create or change a `DEMO` host.
- The sandbox's host key is pinned from the wrapper's output, delivered over the authenticated control channel, so there
  is no trust on first use.
- The feature is off by default and not exposed at all when off.

## Consequences

- The "no container runtime socket" rule stays intact: the web app never has one. The exception that the first design
  needed is withdrawn.
- No new dependency (the first design needed `docker-java`); the existing SSH client is reused.
- Cost: a machine to run and a wrapper script to write and test. Every sandbox is reached through the VM.
- A control-key compromise lets an attacker create and destroy sandboxes (up to the cap), nothing more. A sandbox escape
  lands as an unprivileged user inside a VM that holds nothing and has no route out.
- Rootless limits need cgroup v2 delegation, and `ping` needs a sysctl; both are set by the VM's setup. The capability
  list and `userns=auto` ranges are to be verified by running sshd and sudo under them.
- The control key is held by the web app for now, the same temporary arrangement as ADR 0005, until the signer exists.

## Alternatives considered

- Docker-in-Docker with `docker-java`: rejected for the reasons above.
- Rootless Docker: similar isolation, but all containers share one uid range, and the Docker API still cannot be narrowed.
- Sysbox, gVisor or Kata: stronger or unprivileged isolation, but they need the same kind of dedicated host and add moving
  parts. Worth revisiting if the VM approach proves too heavy.

## Self-service demo accounts

Anyone may ask for a demo with an email address (`shellogue.demo.signup`, off by default). The account is created only when
the emailed link is first used (it then works again for the life of the demo, signing in to the same account), ends 24 hours later (unusable at that instant, then swept: shells closed, sandboxes
destroyed, account deleted) and cannot be an administrator. Abuse is limited by identical answers whatever the address,
per-address, per-IP and daily limits, and by never touching an address that belongs to a real
account. The sandbox cap (20) and idle reaper bound what a demo user can consume. There is no cap on accounts: when every machine is in use, demo users wait in a first-come-first-served queue (kept in memory, so single instance) and are connected automatically.

## Lessons from building it

- Rootless containers get a small user-namespace range (`--userns=auto:size=2048`), so every id a container uses must fall
  inside it. sshd's privilege-separation user sits in `nogroup` (65534) by default, which is not mapped, so `setgroups()`
  failed and every login was dropped; the image gives it a system group instead. For the same reason the `ping` sysctl is
  `0 2047`, not the whole id space.
- Root inside a container without `CAP_FOWNER` cannot `chmod` a file somebody else owns, so the entrypoint sets modes
  before it hands ownership to `demo`.
- Podman's tmpfs does not accept `uid=`; the entrypoint chowns the home directory instead.
- A server has several host keys and the SSH client negotiates one. The connector now asks for the type it pinned first,
  so a key pinned from `ssh-keyscan` (ed25519) is the one that gets presented.
- The VM's network is user-mode QEMU with `restrict=yes` on a development machine, which needs no libvirt, no root and no
  bridge, and gives the guest no way out at all; the nftables rule for the sandbox user is a second layer.
