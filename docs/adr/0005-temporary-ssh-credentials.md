# ADR 0005: temporary server-held SSH keys and interrupt behaviour

Status: accepted as a temporary measure

## Keys

The plan has a separate signer process holding per-user, per-host keys, signing only for approved grants.
That does not exist yet. For now the web app generates one Ed25519 key per (user, host), stores the private
key in `user_host_key` encrypted with AES-256-GCM under a key derived from `SHELLOGUE_SECRET`, and uses it
directly. A grant is (Shellogue user, host, target account) (`host_access`), and only accounts on the host's
list (`host_account`) can be granted.

Keys reach the target in one of two ways. Either an administrator installs the public key by hand, or the
host has a management account: Shellogue connects as it with the administrator's own key pair (`admin_key`,
encrypted the same way) and runs `sudo -n /usr/local/sbin/shellogue-authkeys <account>`, feeding the keys on
standard input. The sudoers rule names only that script. The script replaces just the lines tagged
`shellogue:<user>` in that account's `authorized_keys`, refuses `root` and system accounts, and rejects any
line that is not a plain ed25519 key (so no `command=` or `from=` options). Keys are installed again after
every grant or removal, so removing access also removes the key from the target.

The host page offers a generated setup script (`/admin/hosts/{id}/enable-management.sh`) that an operator reads and runs
once as root on the target. It creates the management account only if absent (and refuses an existing system account),
installs the helper, writes the single sudoers rule, and authorises the downloading administrator's public key under a
`shellogue-admin:<user>` tag. Every value in it is validated before it is generated, and it is safe to run again.

What this does not give you, and the plan requires: a compromised web app can use every stored key (it
holds the secret), there is no request and approval flow, and the administrator's key is a standing credential for the management account. Removing a
user's access ends their live shells and stops new ones; the key is removed from the target too when the host has a management account, and stays there otherwise.

If `SHELLOGUE_SECRET` is unset a random key is made at startup: stored keys become unreadable after a
restart and are replaced, so the public keys must be installed again. Replace all of this with the signer.

## Host keys and egress

Host keys are pinned by an administrator after checking the fingerprint; a different key blocks the
connection and only an administrator can accept it. Connections go through `EgressPolicy`: the name is
resolved once, every address is checked, and the connection is made to the resolved address. Loopback is
refused unless `SHELLOGUE_ALLOW_LOOPBACK=true` (development and tests). Link-local (which includes cloud
metadata), multicast and unspecified addresses are always refused.

## Command boundaries and interrupt

Each command runs in one persistent shell, base64-encoded and run with `eval`, between markers carrying a
random per-command nonce. Output cannot forge the markers without the nonce. Exit status and working
directory come from the same marker and are only as trustworthy as the remote shell.

The shell has no terminal, so a single process cannot be interrupted. Stop (or `/stop`) closes the shell and
the next command starts a new one, which resets its working directory and environment. The UI says so.

## Not done yet

Conversation output is not stored (only the conversation list is), there is no audit log, and commands
reading from the terminal (such as `vim` or `sudo` prompts) do not work until terminal mode exists.
