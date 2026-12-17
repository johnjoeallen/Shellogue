# Running a demo

Shellogue can give each demo user a throwaway Debian 13 or Ubuntu 24.04 machine. This page builds the sandbox VM on a
development machine and turns the feature on. The design and its reasons are in
[demo-sandboxes.md](demo-sandboxes.md) and [ADR 0007](adr/0007-demo-sandboxes.md).

## What you get

```
browser ──► Shellogue ──ssh (one forced command)──► sandbox VM ──► rootless Podman ──► demo containers
                │                                                                          ▲
                └────────────── ordinary SSH to the container's published port ────────────┘
```

- The VM is a Debian 13 guest with rootless Podman, built by `demo-vm/vm.sh`. On a development machine it is plain
  QEMU/KVM with user-mode networking (`restrict=yes`): **the guest can reach nothing**, not the internet and not your
  LAN. Only `127.0.0.1` on the host reaches it (SSH on 2200, sandboxes on 22000 to 22039).
- Shellogue holds **no container runtime credential**. It holds one SSH key, and the VM lets that key run only
  `/usr/local/bin/shellogue-sandbox`, which validates its arguments, takes images from its own table and always applies
  the hardened options. Nothing a compromised web app sends can choose a container option.
- Each container has 256 MB of memory, half a CPU, 128 processes, no capabilities beyond what sshd and sudo need, tmpfs
  `/tmp` and home, its own user-namespace range, and no network access. At most 20 run at once. They are removed after
  30 idle minutes (Shellogue) and 4 hours (the VM's own timer), whichever comes first.

## Build and start the VM

You need `qemu-system-x86_64`, `qemu-img`, `cloud-localds` (package `cloud-image-utils`), `ssh`, `curl`, access to
`/dev/kvm`, and Docker or Podman to build the images. No libvirt and no root.

```
demo-vm/vm.sh build          # downloads Debian 13 once, installs Podman; the only time the guest has network access
demo-vm/vm.sh start          # boots it with no network access for the guest
demo-vm/vm.sh load-images    # builds shellogue-demo:debian13 and :ubuntu24 here and copies them into the VM
```

Everything lives in `~/.local/share/shellogue-demo-vm` (override with `SHELLOGUE_VM_DIR`). `vm.sh status`, `stop`, `ssh`
and `destroy` do what they say.

## Turn it on

1. Start Shellogue with the feature enabled and loopback allowed (development only; the egress policy blocks loopback
   by default):

   ```
   SHELLOGUE_DEMO_ENABLED=true \
   SHELLOGUE_ALLOW_LOOPBACK=true \
   SHELLOGUE_DEMO_CONTROL_HOST_KEY="$(demo-vm/vm.sh host-key)" \
   mvn spring-boot:run
   ```

2. Sign in as an administrator and open `/admin/demo`. It shows Shellogue's control key and the exact command that
   installs it, restricted to the one wrapper command:

   ```
   demo-vm/vm.sh authorize-control 'ssh-ed25519 AAAA…'
   ```

3. Create a **demo user** at `/admin/users` (tick "Demo user"). Sign in as them: the sidebar offers the demo machines.
   Clicking one creates the sandbox in a few seconds and opens a shell on it. "Reset" throws it away and starts afresh.

A demo user can use nothing but demo sandboxes, and an administrator cannot grant them anything else or be one. Sandbox
hosts are created and granted only by the demo service, never through the add-host pages, and are not listed there.

## Letting anyone ask for a demo

Set `SHELLOGUE_DEMO_SIGNUP=true` (it needs the sandboxes above and working SMTP). The sign-in page then links to `/demo`:

1. A visitor enters an email address. The answer is always "a link is on its way", whatever the address.
2. The emailed link, valid for 15 minutes and usable once, opens a page with a button. Pressing it creates a demo account
   with a random name (`demo-1a2b3c4d`) and signs the visitor in. There is no password; they get back in through the
   "email me a sign-in link" option while the demo lasts.
3. The account ends 24 hours after activation. It stops working at that moment, and within a minute the sweeper closes its
   shells, destroys its sandboxes and deletes the account. The address can then ask for a new demo.

The limits that keep a public form safe: one live demo per address (asking again sends a sign-in link to it, not a second
account), an address that belongs to a real account never gets mail or a demo, 3 requests per address per hour, 5 per IP
per hour, a daily cap on mail sent overall, and a cap on live demo accounts (the page says when it is full). Everything is
in the audit log (`demo.request.*`, `demo.activate`, `demo.expire`). The sandbox cap and the idle reaper still apply, so
a demo user cannot hold more than a few machines or keep one idle.

## Adding a distribution

1. Add `key=base-image` to `IMAGES` in `demo-images/build.sh`.
2. Add `IMAGE_<key>=localhost/shellogue-demo:<key>` to the VM's `/etc/shellogue-sandbox.conf` (in `demo-vm/vm.sh build`,
   next to the others).
3. Add `key:Label` to `SHELLOGUE_DEMO_IMAGES`.

The Containerfile works for any Debian-family base with `openssh-server`, `sudo` and `useradd`.

## On a server

Use a real VM with an isolated bridge instead of QEMU user networking: give the guest a private address that only
Shellogue can reach, block its outbound traffic at the host firewall, and set `SHELLOGUE_DEMO_HOST` to that address. Do not
put it on a network with anything else you care about. The VM holds nothing of value and can be rebuilt from
`demo-vm/cloud-init.yaml` at any time.

## Tests

- `SandboxWrapperTests` runs the real wrapper against a stub `podman`: hardened options always present, every malformed
  argument refused with nothing started, the cap and the reaper.
- `DemoSandboxTests` covers the approval bypass and the rules around it against a scripted VM.
- `DemoSignupTests` covers the emailed-link flow, the limits, expiry and the sweeper.
- `DemoVmIntegrationTests` (opt-in, `SHELLOGUE_DEMO_VM=1`, VM running with images loaded) provisions a real Debian
  sandbox, connects with the generated key, runs `cat /etc/os-release` and destroys it.
