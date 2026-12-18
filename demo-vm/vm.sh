#!/usr/bin/env bash
# The Shellogue sandbox VM on this machine: plain QEMU/KVM, no libvirt, no root, no bridge.
#
#   demo-vm/vm.sh build                  download Debian 13, install rootless Podman, set the VM up (needs internet, once)
#   demo-vm/vm.sh start                  boot it with NO network access for the guest (QEMU "restrict=yes")
#   demo-vm/vm.sh load-images            build the demo images here and copy them into the VM
#   demo-vm/vm.sh update                 install this checkout's demo-vm/shellogue-sandbox in the running VM (no rebuild)
#   demo-vm/vm.sh host-key               print the VM's SSH host key (set it as SHELLOGUE_DEMO_CONTROL_HOST_KEY)
#   demo-vm/vm.sh authorize-control KEY  allow Shellogue's control key to run ONLY shellogue-sandbox
#   demo-vm/vm.sh status | stop | ssh [args] | destroy
#
# The VM's SSH host key is made once, on this machine ($STATE/host_ed25519), and put into every VM built here: destroying
# and rebuilding the VM does not change it, so SHELLOGUE_DEMO_CONTROL_HOST_KEY stays valid.
#
# The guest reaches nothing: user-mode networking with restrict=yes drops every outbound connection. The host reaches
# the guest on 127.0.0.1 (SSH on 2200, sandboxes on 22000-22039), which is where a Shellogue on this machine connects.
# To let a Shellogue on ANOTHER machine use it, also listen on this machine's LAN address:
#   SHELLOGUE_VM_BIND=10.0.0.160 demo-vm/vm.sh start
# which also needs the VM built with a route back to that network (once, when you build it):
#   SHELLOGUE_VM_CLIENT_NET=10.0.0.0/24 demo-vm/vm.sh build
# and allow only that Shellogue to reach those ports (see docs/running-a-demo.md); the guest itself still reaches nothing. Shellogue's egress policy blocks loopback by default, so run it with SHELLOGUE_ALLOW_LOOPBACK=true.
# On a server, use a bridge instead (see docs/running-a-demo.md).
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
STATE="${SHELLOGUE_VM_DIR:-$HOME/.local/share/shellogue-demo-vm}"
IMAGE_URL="${SHELLOGUE_VM_IMAGE_URL:-https://cloud.debian.org/images/cloud/trixie/latest/debian-13-genericcloud-amd64.qcow2}"
MEMORY="${SHELLOGUE_VM_MEMORY:-8G}"
CPUS="${SHELLOGUE_VM_CPUS:-4}"
DISK="${SHELLOGUE_VM_DISK:-24G}"
SSH_PORT="${SHELLOGUE_VM_SSH_PORT:-2200}"
PORT_MIN="${SHELLOGUE_VM_PORT_MIN:-22000}"   # the ports are only worth changing to run a second VM beside the first, for testing
PORT_MAX="${SHELLOGUE_VM_PORT_MAX:-22039}"
[[ "$SSH_PORT" =~ ^[0-9]{1,5}$ && "$PORT_MIN" =~ ^[0-9]{1,5}$ && "$PORT_MAX" =~ ^[0-9]{1,5}$ && "$PORT_MIN" -le "$PORT_MAX" ]] || { echo "error: bad SHELLOGUE_VM_SSH_PORT or port range" >&2; exit 1; }
GUEST_IP=10.0.2.15   # the fixed address QEMU's user-mode network gives the guest
CLIENT_NET="${SHELLOGUE_VM_CLIENT_NET:-}"   # build time: the network a remote Shellogue connects from, e.g. 10.0.0.0/24
BIND="${SHELLOGUE_VM_BIND:-}"   # optional extra address (this machine's LAN address) the forwarded ports also listen on

die() { echo "error: $*" >&2; exit 1; }
need() { command -v "$1" >/dev/null || die "$1 is not installed"; }

ssh_opts() {
    echo -n "-p $SSH_PORT -i $STATE/operator -o IdentitiesOnly=yes -o StrictHostKeyChecking=accept-new -o UserKnownHostsFile=$STATE/known_hosts -o LogLevel=ERROR"
}
# shellcheck disable=SC2046
# shellcheck disable=SC2029
vm_ssh() { ssh $(ssh_opts) sandbox@127.0.0.1 "$@"; }

running() { [ -f "$STATE/qemu.pid" ] && kill -0 "$(cat "$STATE/qemu.pid")" 2>/dev/null; }

forwards() {
    local addr p
    for addr in 127.0.0.1 ${BIND:+"$BIND"}; do
        [ "$addr" = 127.0.0.1 ] || printf ','
        printf 'hostfwd=tcp:%s:%s-:22' "$addr" "$SSH_PORT"
        for ((p = PORT_MIN; p <= PORT_MAX; p++)); do printf ',hostfwd=tcp:%s:%s-%s:%s' "$addr" "$p" "$GUEST_IP" "$p"; done
    done
}

qemu_common() {
    echo -enable-kvm -cpu host -m "$MEMORY" -smp "$CPUS" -drive "file=$STATE/disk.qcow2,if=virtio,format=qcow2" \
         -drive "file=$STATE/seed.iso,if=virtio,format=raw,readonly=on" -display none -serial none
}

cmd_build() {
    need qemu-system-x86_64; need qemu-img; need cloud-localds; need curl; need ssh-keygen; need base64
    [ -w /dev/kvm ] || die "/dev/kvm is not writable: add yourself to the kvm group"
    mkdir -p "$STATE"; chmod 700 "$STATE"
    [ -f "$STATE/operator" ] || ssh-keygen -q -t ed25519 -N '' -C shellogue-vm-operator -f "$STATE/operator"
    # The VM's own SSH host key, made once and reused by every build, so a rebuild does not change what Shellogue pins.
    [ -f "$STATE/host_ed25519" ] || ssh-keygen -q -t ed25519 -N '' -C shellogue-vm-host -f "$STATE/host_ed25519"
    if [ ! -f "$STATE/base.qcow2" ]; then
        echo "==> downloading $IMAGE_URL"
        curl -fL --progress-bar -o "$STATE/base.qcow2.part" "$IMAGE_URL"
        mv "$STATE/base.qcow2.part" "$STATE/base.qcow2"
    fi
    echo "==> creating the disk"
    cp "$STATE/base.qcow2" "$STATE/disk.qcow2"
    qemu-img resize -q "$STATE/disk.qcow2" "$DISK"

    [[ -z "$CLIENT_NET" || "$CLIENT_NET" =~ ^[0-9]{1,3}(\.[0-9]{1,3}){3}/[0-9]{1,2}$ ]] \
        || die "SHELLOGUE_VM_CLIENT_NET must look like 10.0.0.0/24"
    local pub wrapper conf
    pub="$(cat "$STATE/operator.pub")"
    wrapper="$(base64 -w0 "$HERE/shellogue-sandbox")"
    conf="$(printf 'BIND=%s\nPORT_MIN=%s\nPORT_MAX=%s\nMAX_CONTAINERS=20\nMAX_LIFETIME_SECONDS=14400\nIMAGE_debian13=localhost/shellogue-demo:debian13\nIMAGE_ubuntu24=localhost/shellogue-demo:ubuntu24\nIMAGE_rocky9=localhost/shellogue-demo:rocky9\n' "$GUEST_IP" "$PORT_MIN" "$PORT_MAX" | base64 -w0)"
    sed -e "s|@OPERATOR_KEY@|$pub|" -e "s|@WRAPPER_B64@|$wrapper|" -e "s|@CONF_B64@|$conf|" -e "s|@RETURN_ROUTE@|$CLIENT_NET|" \
        "$HERE/cloud-init.yaml" > "$STATE/user-data"
    {
        echo
        echo 'ssh_keys:'
        echo '  ed25519_private: |'
        sed 's/^/    /' "$STATE/host_ed25519"
        echo "  ed25519_public: $(cut -d' ' -f1,2 "$STATE/host_ed25519.pub")"
    } >> "$STATE/user-data"
    printf 'instance-id: shellogue-sandbox-%s\nlocal-hostname: shellogue-sandbox\n' "$(date +%s)" > "$STATE/meta-data"
    cloud-localds "$STATE/seed.iso" "$STATE/user-data" "$STATE/meta-data"

    echo "==> first boot (this is the only time the guest has network access; it installs packages, then powers off)"
    # shellcheck disable=SC2046
    timeout 1500 qemu-system-x86_64 $(qemu_common) -no-reboot -netdev user,id=n0 -device virtio-net-pci,netdev=n0
    echo "==> built. Next: $0 start && $0 load-images"
}

cmd_start() {
    [ -f "$STATE/disk.qcow2" ] || die "run '$0 build' first"
    if running; then echo "already running"; return 0; fi
    # shellcheck disable=SC2046
    qemu-system-x86_64 $(qemu_common) -daemonize -pidfile "$STATE/qemu.pid" \
        -netdev "user,id=n0,restrict=yes,$(forwards)" -device virtio-net-pci,netdev=n0
    echo -n "waiting for the VM"
    for _ in $(seq 1 90); do
        if vm_ssh true 2>/dev/null; then echo " ... up"; return 0; fi
        echo -n .; sleep 2
    done
    die "the VM did not answer on SSH in time"
}

cmd_stop() {
    running || { echo "not running"; return 0; }
    kill "$(cat "$STATE/qemu.pid")"; rm -f "$STATE/qemu.pid"; echo stopped
}

cmd_status() {
    if running; then
        echo "running (pid $(cat "$STATE/qemu.pid")); ssh: $0 ssh; control host: 127.0.0.1:$SSH_PORT; sandboxes: 127.0.0.1:$PORT_MIN-$PORT_MAX"
        ss -ltn 2>/dev/null | awk -v p=":$SSH_PORT" '$4 ~ p"$" && $4 !~ /^127\./ {print "also listening on " $4 " (for a Shellogue on another machine)"}'
    else echo "stopped"; fi
}

cmd_load_images() {
    running || die "start the VM first"
    local ssh_cmd
    ssh_cmd="ssh $(ssh_opts) sandbox@127.0.0.1"
    SANDBOX_SSH="$ssh_cmd" "$HERE/../demo-images/build.sh" --load
}

cmd_update() {
    running || die "start the VM first"
    vm_ssh 'sudo -n /usr/local/sbin/shellogue-install-wrapper' < "$HERE/shellogue-sandbox" >/dev/null 2>&1 \
        || die "the VM could not install the wrapper. A VM built before 'update' existed has no installer: rebuild it once ($0 stop && $0 destroy && $0 build). If it has one, the wrapper may not parse: run 'bash -n $HERE/shellogue-sandbox'"
    local want have
    want="$(sha256sum "$HERE/shellogue-sandbox" | cut -d' ' -f1)"
    have="$(vm_ssh 'sha256sum /usr/local/bin/shellogue-sandbox' | cut -d' ' -f1)"
    [ "$want" = "$have" ] || die "the installed wrapper is not the one in this checkout"
    echo "wrapper updated (sha256 ${want:0:12}). Sandboxes already running keep their old layout until they are reset."
}

cmd_authorize() {
    local key="${1:-}"
    [[ "$key" =~ ^ssh-ed25519\ [A-Za-z0-9+/=]{1,200}(\ [A-Za-z0-9@._:-]{1,64})?$ ]] || die "give the control key as one ssh-ed25519 public key line"
    running || die "start the VM first"
    local b64
    b64="$(printf '%s' "$key" | base64 -w0)"
    vm_ssh "k=\$(printf %s '$b64' | base64 -d); f=\$HOME/.ssh/authorized_keys; grep -qF \"\$k\" \$f || printf 'restrict,command=\"/usr/local/bin/shellogue-sandbox\" %s\n' \"\$k\" >> \$f; echo authorized"
}

cmd_host_key() {
    running || die "start the VM first"
    need ssh-keyscan
    ssh-keyscan -p "$SSH_PORT" -t ed25519 127.0.0.1 2>/dev/null | grep -v '^#' | cut -d' ' -f2,3
}

cmd_destroy() {
    cmd_stop || true
    rm -f "$STATE/disk.qcow2" "$STATE/seed.iso" "$STATE/user-data" "$STATE/meta-data" "$STATE/known_hosts"
    echo "disk removed (the downloaded base image and operator key are kept in $STATE)"
}

case "${1:-}" in
    build) cmd_build ;;
    start) cmd_start ;;
    stop) cmd_stop ;;
    status) cmd_status ;;
    ssh) shift; vm_ssh "$@" ;;
    load-images) cmd_load_images ;;
    update) cmd_update ;;
    host-key) cmd_host_key ;;
    authorize-control) cmd_authorize "${2:-}" ;;
    destroy) cmd_destroy ;;
    *) sed -n '2,16p' "$0"; exit 1 ;;
esac
