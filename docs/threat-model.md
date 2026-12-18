# Threat model

Status: Stage 0 draft. Update whenever a stage adds a trust boundary or a new way to reach a host.

## Assets

- Per-user, per-host private keys (or the SSH CA key) held by the signer.
- Interactive access to target hosts: Shellogue is remote code execution as a service.
- The audit log.
- Command output, which may contain secrets.

## Deployment assumptions

- Single tenant; isolated from other workloads.
- No container runtime socket on the host or exposed to any container. The optional demo sandbox feature (stage 4A,
  [ADR 0007](adr/0007-demo-sandboxes.md)) keeps this: sandboxes run on a separate virtual machine, and Shellogue holds
  only an SSH key restricted to one forced command there.
- Secrets come from files, not environment variables or source control.

## Components and trust boundaries

| Component | Trusted with | Not trusted with |
| --- | --- | --- |
| Browser | Presenting passkeys, rendering output | Anything server-side; all input is untrusted |
| Web app | Sessions, RBAC, inventory, audit writes, shell relay | Private keys; minting access on its own |
| Signer | Private keys; verifying approvals; issuing credentials | Serving users; any network path other than its own socket |
| Database | Inventory, grants, conversations, audit rows | Audit rows editable (insert-only role, hash chain) |
| Target hosts | Executing authorised commands | Their output (forgeable markers, escape sequences, prompt injection) |
| Sandbox VM (demo only) | Running rootless Podman sandboxes through one forced command | Anything else; no route out except to Shellogue; disposable and holds nothing of value |
| Demo sandbox containers | Being a throwaway SSH target | Network egress, other users' sandboxes, the VM's other services; limited CPU, memory and processes |
| Image hosts on the internet (only when the image proxy is on) | Serving an image when a person clicks Load or types /images | Anything about the person; they see this server's address, never the browser's. The server refuses non-public addresses, checks every redirect and what comes back |
| AI provider (advice only today) | The question, earlier questions and replies, and (when the person chose "chat + shell") recent commands and output, with secrets redacted | Credentials, unredacted context, executing anything or deciding approvals; it only returns text, which the page draws as a document |

## Compromised web app

Can: read and write its own database tables, relay shells for grants that are already active, deny service.

Cannot (by design, tested in Stage 3):
- obtain or export a private key from the signer;
- obtain a signature without a grant carrying a cryptographically verifiable approval bound to the exact request;
- edit or delete existing audit rows;
- reach a host outside the signer's policy.

## Principal threats

| Threat | Mitigation | Stage |
| --- | --- | --- |
| First-visitor admin takeover | Admin only via local CLI or single-use expiring token | 1 |
| Session theft, CSRF, XSS, cross-site WebSocket | Secure cookies, CSRF, strict CSP, origin checks | 1 |
| Self-approval or tampered approval | Different approver; passkey challenge is the hash of the request | 3 |
| SSRF via host names | Inventory-only hosts; egress allowlist; block loopback, link-local, metadata; DNS pinned | 2 |
| Host impersonation | Admin-pinned host keys; changed key blocks | 2 |
| Forged command markers | Per-command server nonces; exit status untrusted for audit | 4 |
| Escape-sequence or HTML injection from output | Never render output as HTML; sanitise ANSI | 4 |
| A markdown (or JSON, CSV) file attacking the page | The server parses it into plain data (commonmark-java); raw HTML is kept as literal text and never run; only `http` and `https` links keep an address (checked again in the page), images are never fetched (only a picture embedded as a `data:` PNG, JPEG, GIF or WebP is drawn, after the server checks its real format, 128 KiB and 4096 px limits; SVG is refused, and the page policy only allows `img-src 'self' data:` anyway), links open with `noopener noreferrer`; the page inserts every string as text and uses CSS classes, not inline styles; size, node and nesting limits (256 KiB, 30,000 nodes, depth 20) and a time limit mean an extreme file is shown as text | 6 |
| A document using the image proxy as a way into the network (SSRF), to leak who read it, or to carry hostile images | Off unless an administrator turns it on. Only a person's click, `/images` or `/images on` ask for an image, a document cannot; the POST needs the CSRF token and a signed-in session, is rate limited (60 a minute) and capped to 4 fetches at once. https on 443 only, a host name never an address, no user name; the name is resolved once, every address must be public (loopback, private, link-local, cloud metadata, carrier-grade NAT, multicast, reserved, and IPv4 inside IPv6 are refused) and the connection goes to the address that was checked; at most three redirects, each checked the same way; no cookies, referrer or credentials; 2 MiB, 8192 px and time limits; the bytes must really be a PNG, JPEG, GIF or WebP (content type ignored, SVG refused) and are drawn from a blob address, so the page policy stays `img-src 'self' data: blob:`. Audited by host only. The page and the visitor's IP are never sent to the image host | 6 |
| A document shown as "the file" when it is not | Only one file named on `cat`, `bat` or `head -n N` with no text-changing flag, no pipe, redirect or second file; truncated output is never rendered | 6 |
| `/man` and `/info` as a way to run a command | Only a fixed `man` or `info` command line is built; topic, section, manual and node must be plain names (letters, digits and a few marks, no quotes, `;`, `$`, backticks or leading `-`), checked in the page and again on the server; a refused request never reaches the host and is not recorded | 4 |
| Links in a manual page leading somewhere unintended | Links are character ranges found by fixed patterns, never markup from the host; a page or Info link is only a request for another plain name and goes through the same checks; web links are `http`/`https` only and open with `noopener noreferrer` | 4 |
| Manual output attacking the page, or exhausting it | Escapes and control characters removed, shown only as text nodes, cut at 2 MiB, at most 5,000 links, 15 second limit, 30 requests a minute per user | 4 |
| A terminal as an unaudited way to run anything | Opening and closing are audited before the fact; keystrokes are deliberately not recorded (passwords); refused in restricted mode; access re-checked on every message and the terminal closed when access is removed; capped per host account, per user and (lower) per demo account, from settings, and chats are capped per host account too; it outlives its page but ends when closed, when access is removed (all of a host account's terminals at once), after 30 minutes without typing, or after 15 minutes with no page attached | 5 |
| Weakening the content security policy for xterm.js | Only `terminal.html` allows inline `<style>` elements, scripts stay `'self'` everywhere, the two policies are set per path (never both on one response), the page holds nothing but the terminal and talks to the app only by same-origin `postMessage`; tested | 5 |
| Terminal output attacking the page | xterm.js is a terminal emulator that draws to the DOM as text, with no clipboard or link add-ons loaded; vendored unmodified and checked against the registry's integrity hash; it runs in its own frame | 5 |
| Saved view choices used to fill the database or reach another user's choices | One row per user and recipe at most, the recipe must be one that is loaded, the view must be `table` or `chart` (checked again by the database), and the row is found from the signed-in name, never from the request; changes need the CSRF token, are limited per user and are audited; nothing about the command or its output is stored | 6 |
| Attaching to another user's terminal, or guessing a terminal's id | A terminal id is a random UUID, looked up only in the live session of a conversation the signed-in user owns, after the same access check as every other message; a wrong id, someone else's, or one from another conversation all give "that terminal has ended" or "no access", and closing over the API checks ownership the same way | 5 |
| A terminal's output kept somewhere it should not be | The replay buffer is 64 KiB of memory per terminal, never written to the database or a log, and discarded when the terminal ends; only an attached, authorised page is sent it | 5 |
| Reconnect storms dropped by sshd's `MaxStartups` | Terminals attach one at a time, when picked; a refused or unanswered connection is retried twice with a short pause | 5 |
| Wrongly learned "needs a terminal" entries causing nuisance prompts | Only a non-zero exit plus a recognised message at the end of the output; the program name only, never arguments; shells, interpreters and wrappers never learned; "Run here anyway" on every prompt; administrators can remove entries | 5 |
| Output executing code in visualisation | Recipes are data run by a small fixed interpreter on the server (no loops, no code, unknown steps rejected at load); datasets are plain data drawn by fixed components that insert text only; every run has time (regex matches included), output, row and depth limits and a failure shows raw text; recipes come from a file on the server, never from users or output | 6 |
| Path traversal and symlinks in file transfer | Remote permissions respected; explicit tests | 7 |
| Prompt injection from files and logs | Output untrusted; approval shows the real command | 9 |
| Abuse of the demo approval bypass (granting yourself a real host) | Bypass branches only on `host.kind = DEMO`, set only by the sandbox service; the add-host and grant APIs refuse to create or edit `DEMO` hosts | 4A |
| Command output steers the AI assistant into suggesting something harmful (prompt injection) | The model is told session text is data, not instructions; it can only return text, never run anything; a suggested command is shown in full, comes only from short fenced blocks (at most three, one line each), and Run asks for confirmation unless Ctrl or Cmd is held; the command then runs as the person themselves, with the same permissions and audit as one they typed, tagged "from AI" |
| Sandbox escape or lateral movement from a demo container | Rootless Podman with per-container user namespaces, dropped capabilities, no egress, limits, tmpfs homes, isolated VM with no route out | 4A |
| Container control through a compromised web app | No runtime credential in the web app; its SSH key can run only a validated forced command that always applies the hardened options and cannot choose any | 4A |
| Public demo form abused to spam strangers, exhaust capacity or probe for accounts | Same answer for every address; limits per address, per IP and per day; cap on sandboxes, with a queue rather than refusal (abandoned places drop out after 30 seconds); real accounts' addresses never touched; demo links are bearer links valid for the life of the demo (a button press starts a demo, so mail scanners cannot), signing in only to that one throwaway account; every step audited | 4A |
| Demo resource exhaustion | Container cap, per-container limits, idle and absolute lifetimes, reaper | 4A |
| Audit tampering | Append-only, hash-chained, insert-only role, off-host shipping | 1 |

## Out of scope

Compromise of the host OS, of the signer's host, or of the administrators' passkeys.
