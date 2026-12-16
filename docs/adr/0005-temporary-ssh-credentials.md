# ADR 0005: temporary server-held SSH keys and interrupt behaviour

Status: accepted as a temporary measure

## Keys

The plan has a separate signer process holding per-user, per-host keys, signing only for approved grants.
That does not exist yet. For now the web app generates one Ed25519 key per (user, host), stores the private
key in `user_host_key` encrypted with AES-256-GCM under a key derived from `SHELLOGUE_SECRET`, and uses it
directly. An administrator installs the public key (shown on the host page) in the account's
`authorized_keys`, and grants the user access to the host (`host_access`).

What this does not give you, and the plan requires: a compromised web app can use every stored key (it
holds the secret), there is no request and approval flow, and no per-grant revoke on the target. Removing a
user's access ends their live shells and stops new ones, but leaves the public key on the target.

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
