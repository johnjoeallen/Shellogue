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
a program in the terminal, and closing the terminal never touches the conversation. A terminal nobody types in for 30
minutes is closed with the rest of an idle session. (How many may be open, and what happens when the page goes away,
changed: see "Several terminals" below.)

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
- Not done: file upload and download through the terminal, and recording sessions (deliberately).

## Chats and terminals as tabs of a host account (amended 2026-12-18)

Terminals no longer belong to the chat they were opened from. A user's terminals on one host account live in a
*workspace* (one per user, host and account, held in memory like the shells), and a host account can have several chats.
The reason is closing: if a terminal belonged to a chat, closing that chat would have to kill terminals the user had not
asked to close. So a terminal starts in the current directory of the chat it was opened from and is independent after
that; the page lists the same terminals under every chat of the host account.

- The tab bar has two groups, chats and terminals, each with its own **+**; the last chat and the last terminal tab
  cannot be closed (an ended last terminal is a place to start a fresh one). Chats and terminals can be renamed
  (80 and 40 characters, one line of plain text, audited for chats).
- Limits follow the workspace: terminals are capped per host account and per user, chats per host account, each lower for
  a demo account. The old per-conversation terminal cap is gone.
- Blocking or revoking access, or removing a host or account, closes the workspace's terminals at once, as it did
  the conversation's.
- A terminal opened for one program (the *Open in terminal* offer) is told to close itself: the command is typed into the
  terminal's own shell followed by `; [ $? -eq 0 ] && exit`, so a program that ends well closes the tab and one that
  fails leaves it for the error to be read. The suffix is added only where appending text cannot change the meaning of the
  line (no comment, line break, background `&`, here-document, or unclosed quote or bracket); otherwise the command is typed
  as it is and the terminal stays. A terminal the user opens themselves is never closed for them.

## Several terminals, kept across reloads (amended 2026-12-17)

The first version had one terminal per conversation, tied to its browser connection: a reload ended it. That made
switching between the chat and a terminal destructive. It is now:

**A conversation is a set of tabs.** The chat, plus any number of terminals, each on its own SSH connection. Switching
tabs hides and shows; only the **x** on a tab ends that terminal. Terminal frames are never moved in the page, because
moving an iframe reloads it and would drop its connection; they live in a permanent layer and are shown and hidden.

**A terminal outlives its browser connection.** A page *attaches* to a terminal and *detaches* when it goes away; the
program keeps running. Attaching replays the last 64 KiB of output (an in-memory ring buffer, never stored, discarded with
the terminal; the first line is dropped when output has wrapped so it never starts in the middle of a character or an
escape sequence) and then streams live. Only text is replayed, so after attaching the terminal is made one row shorter
and then restored, which makes a full-screen program redraw. One page is attached at a time: attaching replaces the
previous page, which is told. The cost of surviving is that a program can keep running with nobody watching, so:

- a terminal with no page attached for 15 minutes is closed (`SHELLOGUE_TERMINALS_DETACHED_MINUTES`);
- the session's 30-minute idle rule (no typing) still closes everything;
- blocking or revoking access closes every terminal of the conversation at once, as before;
- a terminal id is a random UUID found only inside a conversation the user owns, after the usual access check.

**Limits are settings, not constants:** 4 per host account and 8 per user by default, 2 per self-service demo account,
because demo users share a small pool of sandbox machines. The numbers are starting points, not measurements.

**A refused connection is retried.** sshd drops some connections at random when many logins are in progress
(`MaxStartups`), so opening a terminal retries a refused or unanswered connection twice, with a short pause. Failures that
will not go away (a changed host key, a rejected key, no access) are never retried. A reloaded page attaches to its
terminals one at a time, when each tab is picked, which also keeps the burst small.

**Audit:** opening and closing are recorded as before, and attaching is recorded too (which terminal, from which
address). Typed text and screen contents still are not.
