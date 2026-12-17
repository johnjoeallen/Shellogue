# ADR 0007: Demo sandboxes on a dedicated Docker-in-Docker daemon

Status: proposed. Date: 2026-12-17. Specification: [demo-sandboxes.md](../demo-sandboxes.md).

## Context

To demonstrate Shellogue, a visitor should get a disposable Linux machine without an administrator registering one. The
threat model and the plan both say Shellogue must not run next to a container runtime socket. A feature that drives a
Docker daemon contradicts that, so the exception has to be explicit and narrow.

## Decision

- Demo sandboxes are an optional feature, off by default (`shellogue.demo.enabled=false`), and not exposed at all when
  off.
- The daemon is a **dedicated** Docker-in-Docker daemon used for nothing else. It listens only on the private network
  shared with the web app, never on the host's runtime socket and never published. Sandboxes run in it, on an internal
  network with no egress by default.
- A demo instance is for demonstrations. It is not to be enabled on an instance that holds real hosts or real users'
  access, because a compromised web app there could drive the daemon.
- Sandboxes are ordinary SSH targets reached through the normal host, key and session code. The only special case is
  how access is granted: `host.kind = DEMO` set by `DemoSandboxService`, and approval logic branches on that field and
  nothing else. The normal add-host API and UI cannot create or change a `DEMO` host.
- Containers are labelled, capped in number, memory, CPU and processes, run with dropped capabilities and tmpfs homes,
  and are removed by a reaper that touches only labelled containers.

## Consequences

- The web app holds a credential for a root-equivalent API (inside the DinD daemon). A web app compromise on a demo
  instance means control of that daemon and its sandboxes, and, because DinD is privileged, a path to the machine that
  runs it. That is accepted only because a demo instance holds nothing else of value.
- An unauthenticated TCP Docker API is open to anything on its network. The daemon must be on a network with nothing
  else attached, or use TLS.
- Whether the hosting platform can run a privileged DinD sidecar at all is an open question.
- `docker-java` is a new dependency and needs approval.
