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
 * The browser's channel to one interactive terminal. Messages from the browser: open (a new terminal), attach (one that
 * is already running), in, resize and close. Messages to it: opened, out, closed, detached, error.
 *
 * <p>A terminal belongs to the user's {@link Workspace} on a host account, not to the chat it was opened from, and it
 * outlives its socket: reloading the page or losing the connection only detaches, and the page attaches again to see
 * recent output and carry on. A terminal ends when it is closed, when its program exits, when access to the host is
 * blocked or revoked, when nobody has typed in it for 30 minutes, or when nobody has been attached to it for too long
 * (see {@link WorkspaceLimits}).
 *
 * <p>Access is checked on every message through {@link ShellSessions#forUser}, so a user who loses the host loses every
 * terminal at once. Keystrokes and screen contents are never recorded; opening, attaching and closing are.
 */
@Component
public class TerminalSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(TerminalSocketHandler.class);
    private static final String OUT = "out";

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
                    detach(raw);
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
        // Only "open" and "attach" name a conversation. Everything after acts on this socket's own terminal, whatever the message says.
        UUID conv;
        if (type.equals("open") || type.equals("attach")) {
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
            case "open", "attach" -> {
                if (policy.enabled()) {
                    audit.record(user, "terminal.refused", s.account() + "@" + s.host().name(), "restricted mode", ip);
                    throw new IllegalArgumentException("Restricted mode: the terminal is not available, because it runs anything.");
                }
                if (raw.getAttributes().get("terminal") != null) throw new IllegalStateException("A terminal is already shown on this connection.");
                int cols = m.path("cols").asInt(80), rows = m.path("rows").asInt(24);
                var listener = listenerFor(out);
                String target = s.account() + "@" + s.host().name();
                TerminalSession t;
                String start = "";
                Workspace w = sessions.workspace(s);
                if (type.equals("attach")) {
                    t = w.terminal(m.path("id").asString(""));
                    if (t == null) throw new IllegalStateException("That terminal has ended.");
                    audit.recordQuietly(user, "terminal.attach", target, "terminal " + t.number(), ip);
                } else {
                    WorkspaceLimits limits = sessions.limits();
                    boolean demo = sessions.isDemoUser(s.userId());
                    int perHost = limits.terminalsPerHostAccount(demo);
                    if (w.terminalCount() >= perHost) {
                        throw new IllegalStateException("There are already " + perHost + " terminals open on " + target + ". Close one first.");
                    }
                    if (sessions.terminalsOpen(s.userId()) >= limits.terminalsPerUser(demo)) {
                        throw new IllegalStateException("Too many terminals are open. Close one first.");
                    }
                    start = m.path("command").asString("");
                    if (start.length() > ShellSession.MAX_COMMAND_BYTES) throw new IllegalArgumentException("The command is too long.");
                    // Written before the terminal opens: if the audit log cannot be written, there is no terminal.
                    audit.record(user, "terminal.open", target, start.isEmpty() ? "" : "started with: " + start, ip);
                    // Started where the chat it was opened from is.
                    t = w.openTerminal(cols, rows, s.cwd(), reason ->
                            // Recorded before the page is told, so what it sees is never ahead of the log.
                            audit.recordQuietly(user, "terminal.close", target, reason, ip));
                }
                raw.getAttributes().put("terminal", t);
                raw.getAttributes().put("listener", listener);
                raw.getAttributes().put("shell", s);
                raw.getAttributes().put("conv", conv);
                send(out, Map.of("t", "opened", "id", t.id(), "n", t.number()));
                t.attach(listener); // replays recent output first when this is a reattach
                try {
                    if (type.equals("attach")) t.nudge(cols, rows); // a full-screen program redraws itself
                    else if (!start.isBlank()) {
                        // A terminal opened for one program closes itself when the program ends well (see TerminalAutoExit).
                        String line = m.path("autoExit").asBoolean(false) ? TerminalAutoExit.wrap(start) : start.strip();
                        t.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                    }
                } catch (IOException e) {
                    throw new SshFailure(SshFailure.Kind.UNREACHABLE, "The terminal closed straight away.", e);
                }
            }
            case "in" -> {
                TerminalSession t = (TerminalSession) raw.getAttributes().get("terminal");
                if (t == null || !t.isOpen()) throw new IllegalStateException("No terminal is open.");
                byte[] data = m.path("data").asString("").getBytes(StandardCharsets.UTF_8);
                sessions.workspace(s).touch();
                try { t.write(data); } catch (IOException e) { detach(raw); }
            }
            case "resize" -> {
                TerminalSession t = (TerminalSession) raw.getAttributes().get("terminal");
                if (t == null || !t.isOpen()) return;
                try { t.resize(m.path("cols").asInt(80), m.path("rows").asInt(24)); } catch (IOException e) { detach(raw); }
            }
            case "close" -> {
                TerminalSession t = (TerminalSession) raw.getAttributes().get("terminal");
                // An explicit close, unlike a lost connection, ends the program. The page is still attached while it
                // ends, so it hears "closed".
                if (t != null) sessions.workspace(s).closeTerminal(t.id());
                detach(raw);
            }
            default -> send(out, Map.of("t", "error", "message", "Unknown message."));
        }
    }

    /** The socket stops showing its terminal. The terminal itself keeps running. */
    private void detach(WebSocketSession raw) {
        TerminalSession t = (TerminalSession) raw.getAttributes().remove("terminal");
        var l = (TerminalSession.Listener) raw.getAttributes().remove("listener");
        raw.getAttributes().remove("shell");
        if (t != null && l != null) t.detach(l);
    }

    /** What the page is sent as the terminal produces output and ends. */
    private TerminalSession.Listener listenerFor(ConcurrentWebSocketSessionDecorator out) {
        return new TerminalSession.Listener() {
            @Override public void output(byte[] data) {
                send(out, Map.of("t", "out", "data", Base64.getEncoder().encodeToString(data)));
            }
            @Override public void closed(String reason, boolean exited) { send(out, Map.of("t", "closed", "reason", reason, "exited", exited)); }
            @Override public void detached(String reason) { send(out, Map.of("t", "detached", "reason", reason)); }
        };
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
        // A reload or a closed tab only detaches. The terminal and the program in it keep running, to be attached again.
        workers.submit(() -> { synchronized (session) { detach(session); } });
    }
}
