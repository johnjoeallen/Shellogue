#!/bin/sh
# Installs the visitor's public key, makes the (tmpfs) home usable, and runs sshd in the foreground.
set -eu

key="${DEMO_PUBKEY:-}"
case "$key" in
    "ssh-ed25519 "*) ;;
    *) echo "DEMO_PUBKEY must be an ssh-ed25519 public key" >&2; exit 1 ;;
esac
# A single line of base64 and an optional comment, nothing else.
if ! printf '%s\n' "$key" | grep -Eq '^ssh-ed25519 [A-Za-z0-9+/=]+( [A-Za-z0-9@._:-]+)?$'; then
    echo "DEMO_PUBKEY is not a plain ed25519 key line" >&2
    exit 1
fi

# Only the ed25519 host key is used (see sshd_config), so make just that one: `ssh-keygen -A` also makes RSA and ECDSA keys, which
# is slow on a first start and left the key the wrapper reads for a few seconds.
[ -s /etc/ssh/ssh_host_ed25519_key ] || ssh-keygen -q -t ed25519 -N '' -f /etc/ssh/ssh_host_ed25519_key
mkdir -p /run/sshd

# /home/demo is a tmpfs, so it starts empty on every run: put the usual files back.
cp -a /etc/skel/. /home/demo/ 2>/dev/null || true
cp /opt/demo-files/* /home/demo/ 2>/dev/null || true
# Modes are set while root still owns the files: without CAP_FOWNER, root cannot chmod a file owned by someone else.
install -d -m 700 /home/demo/.ssh
printf '%s\n' "$key" > /home/demo/.ssh/authorized_keys
chmod 600 /home/demo/.ssh/authorized_keys
chown -R demo:demo /home/demo

# A few small filesystems, filled to different levels, so that "df -hl" has something worth drawing. The wrapper mounts
# them as tmpfs (see demo-vm/shellogue-sandbox); outside it these folders are ordinary ones and are left alone.
fill() { # <mount point> <file> <megabytes> <owner>
    grep -q " $1 tmpfs " /proc/mounts || return 0
    mkdir -p "$(dirname "$2")"
    dd if=/dev/zero of="$2" bs=1M count="$3" status=none 2>/dev/null || true
    chown -R "$4" "$1" 2>/dev/null || true
}
fill /srv/data /srv/data/orders.db 18 demo:demo
fill /var/log /var/log/app.log 13 root:root
fill /opt/backups /opt/backups/db-nightly.tar.gz 29 demo:demo

exec /usr/sbin/sshd -D -e
