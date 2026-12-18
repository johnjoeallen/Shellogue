#!/usr/bin/env bash
# Builds the demo images with Docker or Podman, then (optionally) loads them into the sandbox VM.
#
#   demo-images/build.sh                       build debian13, ubuntu24 and rocky9 locally
#   SANDBOX_SSH="ssh -p 2200 sandbox@127.0.0.1" demo-images/build.sh --load
#                                              also stream them into the VM's rootless Podman over SSH
#                                              (demo-vm/vm.sh load-images sets SANDBOX_SSH for you)
#
# The VM itself needs no internet: images are built here, where there is, and copied across.
set -euo pipefail
cd "$(dirname "$0")"

ENGINE="${CONTAINER_ENGINE:-$(command -v docker || command -v podman || true)}"
[ -n "$ENGINE" ] || { echo "install docker or podman first" >&2; exit 1; }

# key=base pairs. Adding a distribution is one more line here and one in the VM's /etc/shellogue-sandbox.conf.
IMAGES=("debian13=debian:trixie-slim" "ubuntu24=ubuntu:24.04" "rocky9=rockylinux:9")

LOAD=""
if [ "${1:-}" = "--load" ]; then LOAD="${SANDBOX_SSH:?set SANDBOX_SSH to the ssh command that reaches the sandbox account}"; fi

for pair in "${IMAGES[@]}"; do
    key="${pair%%=*}"; base="${pair#*=}"
    echo "==> shellogue-demo:$key (from $base)"
    "$ENGINE" build -f Containerfile --build-arg "BASE=$base" -t "shellogue-demo:$key" .
    if [ -n "$LOAD" ]; then
        echo "==> loading shellogue-demo:$key into the sandbox VM"
        # SANDBOX_SSH is deliberately word-split: it is a command line such as "ssh -p 2200 sandbox@host".
        # shellcheck disable=SC2086
        "$ENGINE" save "shellogue-demo:$key" | $LOAD podman load
        # Docker's archive names it docker.io/library/…; the wrapper's table uses localhost/… so it never pulls anything.
        # shellcheck disable=SC2086
        $LOAD podman tag "docker.io/library/shellogue-demo:$key" "localhost/shellogue-demo:$key" || true
    fi
done
