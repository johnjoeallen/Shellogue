# ADR 0001: stack

Status: proposed (confirm before Stage 1)

- Backend: Spring Boot 4.2, Java 25.
- Database: PostgreSQL with Flyway (added in Stage 1).
- SSH client: Apache MINA SSHD (candidate; verify certificate, jump-host and algorithm support).
- Frontend: no Node.js and no build step. Plain HTML, CSS and ES modules served by Spring Boot from `static/`; xterm.js (vendored, pinned) for terminal mode in Stage 5. Output is only ever inserted as text nodes.
- Signer: separate process (language open; see plan open questions).
