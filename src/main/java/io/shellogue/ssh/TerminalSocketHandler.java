package io.shellogue.ssh;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import io.shellogue.auth.AuditService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The browser's channel to one interactive terminal. Messages: open, in, resize, close (browser to server) and
 * opened, out, closed, error (server to browser). The terminal lives and dies with its socket: reloading the page ends it.
 *
 * <p>Access is checked on every message through {@link ShellSessions#forUser}, so a user who loses the host loses the
 * terminal at once. Keystrokes and screen contents are never recorded; opening and closing are.
 */
@Component
public class TerminalSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(TerminalSocketHandler.class);
    static final int MAX_TERMINALS_PER_USER = 5;
    private static final String OUT = "out";
    private static final String OPENED_AT = "openedAt";

    private final ShellSessions sessions;
    private final CommandPolicy policy;
    private final AuditService audit;
    private final JsonMapper json = JsonMapper.builder().build();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    TerminalSocketHandler(ShellSessions sessions, CommandPolicy policy, AuditService audit) {
        this.sessions = sessions;
        this.policy = policy;
        this.audit = audit;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession raw) {
        raw.getAttributes().put(OUT, new ConcurrentWebSocketSessionDecorator(raw, 10_000, 4 * 1024 * 1024));
    }

    @Override
    protected void handleTextMessage(WebSocketSession raw, TextMessage message) {
        var out = (ConcurrentWebSocketSessionDecorator) raw.getAttributes().get(OUT);
        String user = raw.getPrincipal() == null ? null : raw.getPrincipal().getName();
        if (user == null) { close(raw, CloseStatus.POLICY_VIOLATION); return; }
        JsonNode m;
        try {
            m = json.readTree(message.getPayload());
        } catch (RuntimeException e) {
            send(out, Map.of("t", "error", "message", "Malformed message."));
            return;
        }
        String type = m.path("t").asString("");
        String ip = io.shellogue.auth.ClientIp.pick(raw.getHandshakeHeaders().getFirst("X-Forwarded-For"),
                raw.getRemoteAddress() instanceof java.net.InetSocketAddress a && a.getAddress() != null ? a.getAddress().getHostAddress() : "");
        // One message at a time per socket, in order: keystrokes must not overtake each other.
        workers.submit(() -> {
            synchronized (raw) {
                try {
                    handle(raw, out, user, ip, type, m);
                } catch (SshFailure e) {
                    ShellSession s = (ShellSession) raw.getAttributes().get("shell");
                    if (s != null) audit.recordQuietly(user, "terminal.failed", s.account() + "@" + s.host().name(), e.kind().name() + ": " + e.getMessage(), ip);
                    send(out, Map.of("t", "error", "kind", e.kind().name(), "message", e.getMessage()));
                    end(raw);
                } catch (IllegalArgumentException | IllegalStateException e) {
                    send(out, Map.of("t", "error", "message", e.getMessage() == null ? "Request refused." : e.getMessage()));
                } catch (RuntimeException e) {
                    log.warn("terminal message failed", e);
                    send(out, Map.of("t", "error", "message", "Something went wrong."));
                }
            }
        });
    }

    private void handle(WebSocketSession raw, ConcurrentWebSocketSessionDecorator out, String user, String ip, String type, JsonNode m) {
        // Only "open" names a conversation. Everything after acts on this socket's own terminal, whatever the message says.
        UUID conv;
        if (type.equals("open")) {
            try {
                conv = UUID.fromString(m.path("conv").asString(""));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("No such conversation.");
            }
        } else {
            conv = (UUID) raw.getAttributes().get("conv");
            if (conv == null) throw new IllegalStateException("No terminal is open.");
        }
        // Checked on every message: access can be revoked at any time, and then this throws.
        ShellSession s = sessions.forUser(user, conv);
        switch (type) {
            case "open" -> {
                if (policy.enabled()) {
                    audit.record(user, "terminal.refused", s.account() + "@" + s.host().name(), "restricted mode", ip);
                    throw new IllegalArgumentException("Restricted mode: the terminal is not available, because it runs anything.");
                }
                if (raw.getAttributes().get("terminal") != null) throw new IllegalStateException("A terminal is already open on this connection.");
                if (!s.terminalOpen() && sessions.terminalsOpen(s.userId()) >= MAX_TERMINALS_PER_USER) {
                    throw new IllegalStateException("Too many terminals are open. Close one first.");
                }
                String start = m.path("command").asString("");
                if (start.length() > ShellSession.MAX_COMMAND_BYTES) throw new IllegalArgumentException("The command is too long.");
                // Written before the terminal opens: if the audit log cannot be written, there is no terminal.
                audit.record(user, "terminal.open", s.account() + "@" + s.host().name(),
                        start.isEmpty() ? "" : "started with: " + start, ip);
                TerminalSession t = s.openTerminal(m.path("cols").asInt(80), m.path("rows").asInt(24), new TerminalSession.Listener() {
                    @Override public void output(byte[] data) {
                        send(out, Map.of("t", "out", "data", Base64.getEncoder().encodeToString(data)));
                    }
                    @Override public void closed(String reason) {
                        // Recorded before the browser is told, so what it sees is never ahead of the log.
                        audit.recordQuietly(user, "terminal.close", s.account() + "@" + s.host().name(), reason, ip);
                        send(out, Map.of("t", "closed", "reason", reason));
                    }
                });
                raw.getAttributes().put("terminal", t);
                raw.getAttributes().put("shell", s);
                raw.getAttributes().put("conv", conv);
                raw.getAttributes().put(OPENED_AT, System.nanoTime());
                send(out, Map.of("t", "opened"));
                try {
                    if (!start.isBlank()) t.write((start.strip() + "\n").getBytes(StandardCharsets.UTF_8));
                } catch (IOException e) {
                    throw new SshFailure(SshFailure.Kind.UNREACHABLE, "The terminal closed straight away.", e);
                }
            }
            case "in" -> {
                TerminalSession t = (TerminalSession) raw.getAttributes().get("terminal");
                if (t == null || !t.isOpen()) throw new IllegalStateException("No terminal is open.");
                byte[] data = m.path("data").asString("").getBytes(StandardCharsets.UTF_8);
                s.touch();
                try { t.write(data); } catch (IOException e) { end(raw); }
            }
            case "resize" -> {
                TerminalSession t = (TerminalSession) raw.getAttributes().get("terminal");
                if (t == null || !t.isOpen()) return;
                try { t.resize(m.path("cols").asInt(80), m.path("rows").asInt(24)); } catch (IOException e) { end(raw); }
            }
            case "close" -> end(raw);
            default -> send(out, Map.of("t", "error", "message", "Unknown message."));
        }
    }

    /** Ends this socket's terminal, if it has one. */
    private void end(WebSocketSession raw) {
        TerminalSession t = (TerminalSession) raw.getAttributes().remove("terminal");
        ShellSession s = (ShellSession) raw.getAttributes().remove("shell");
        if (t != null) t.close();
        if (s != null) s.closeTerminal();
    }

    private void send(ConcurrentWebSocketSessionDecorator out, Map<String, ?> payload) {
        try {
            if (out.isOpen()) out.sendMessage(new TextMessage(json.writeValueAsString(payload)));
        } catch (IOException | RuntimeException e) {
            log.debug("send failed: {}", e.toString());
        }
    }

    private static void close(WebSocketSession s, CloseStatus status) {
        try { s.close(status); } catch (IOException ignored) { }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        // The terminal belongs to this connection: a reload or a closed tab ends it. Programs in it are stopped.
        workers.submit(() -> { synchronized (session) { end(session); } });
    }
}
