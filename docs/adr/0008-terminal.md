# ADR 0008: The terminal view

Status: accepted. Date: 2026-12-17.

## Context

The conversational shell has no terminal. Every command is wrapped in markers and its output is read between them, which
is what makes streaming, exit status and structured output possible. It also means full-screen programs (`vim`, `top`,
`htop`, `nano`, `tmux`) cannot work: they fail with a message about a terminal, or wait for keys that never come.

## Decisions

**A real terminal on its own SSH connection.** `/terminal` opens a login shell on a pseudo-terminal, through a second
connection for the same user, host and account. It is not the conversation's shell and does not share its variables or
aliases; it starts in the conversation's current working directory. Stopping a command in the conversation never kills
a program in the terminal, and closing the terminal never touches the conversation. The terminal lives and dies with
its browser connection: reloading the page or closing the tab ends it and stops what runs in it. A terminal nobody types
in for 30 minutes is closed with the rest of an idle session. A user may hold five at once.

**xterm.js, vendored.** `@xterm/xterm` and `@xterm/addon-fit` are checked in unmodified under `static/vendor/xterm/`
with their MIT licence, downloaded from the npm registry (no Node.js or npm in the build) and checked against the
registry's published integrity hashes. `VERSION.txt` there says how to update them.

**The terminal page is its own document, with its own content security policy.** xterm.js builds `<style>` elements at
run time, which the application's `style-src 'self'` forbids. Rather than weaken the policy for every page, the
terminal is `terminal.html`, shown in a same-origin frame, and only that page is served with `style-src 'self'
'unsafe-inline'`. Scripts stay `'self'` only on every page, and `form-action` is `'none'` there. The two policies are
set per path and never both on one response. The page holds nothing but the terminal; it talks to the application only
by `postMessage`, which both sides restrict to the same origin and to each other's window. `X-Frame-Options` is
`SAMEORIGIN` so the frame can load; the application's own pages still say `frame-ancestors 'none'`.

**Restricted mode has no terminal.** With `SHELLOGUE_RESTRICT_COMMANDS=true` only a short list of read-only commands is
allowed, and a terminal runs anything. It is refused, and the refusal is audited.

**What is recorded.** Opening and closing a terminal are audited (who, host, account, address, why it ended), written
before the terminal opens. What is typed and what is shown are not recorded, because passwords are typed at no-echo
prompts and the plan says never to record them. The consequence is real: **the audit log shows that a terminal was used,
not what was done in it.** Where that is not acceptable, turn the terminal off by running in restricted mode. Commands
the user chooses to start from a "needs a terminal" prompt are recorded as the text the terminal was started with.

**Noticing that a command needs one.** Three independent layers, all of them hints the user acts on:

1. *Before running.* One simple command (not a pipeline, list, redirect or substitution) whose program is on a list of
   always-interactive programs is not run; the page offers "Open in terminal" or "Run here anyway". Non-interactive forms
   are left alone (`top -b`, `tmux ls`, `python script.py`, `vim --version`, `docker exec` without `-t`).
2. *After a failure.* A non-zero exit whose output ends with a recognised message ("not a tty", "TERM environment
   variable not set", "a terminal is required", ...) offers "Run in terminal". The program's name, and the one matching
   line, are remembered for that host, so next time layer 1 offers the terminal first. Arguments are never stored.
   Shells, interpreters, wrappers and tools with many subcommands (`sh`, `python`, `sudo`, `ssh`, `git`, `docker`, ...) are
   told about but never remembered, because their failure says little about the program. Administrators can see and
   remove what has been learned at `/admin/terminal-programs`; removal is audited.
3. *A command that goes quiet.* After eight seconds without output the page says so and offers a terminal or Stop. This is
   the only layer for programs that neither fail nor print.

Nothing is ever re-run automatically: a command that failed may have partly run, so the user clicks.

## Consequences

- Full-screen programs work, with resize, colours and mouse support, over the same host-key and access checks as the shell.
- Access is checked on every message, and revoking access, blocking the host or deleting the account closes the terminal.
- The terminal is an extra way to run anything the account can, with no per-command record. See above.
- Output flow control is crude: a program that floods the terminal faster than the browser reads gets the connection cut.
- Not done: keeping a terminal across page reloads, tabs for several terminals in one conversation, file upload and
  download through the terminal, and recording sessions (deliberately).
