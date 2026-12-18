package io.shellogue.ssh;

import java.io.IOException;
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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The browser's channel to its shells. Messages: attach, run, interrupt (browser to server) and
 * attached, out, end, error (server to browser). Authorisation is checked on every message, not just when
 * the socket opens.
 */
@Component
public class ShellSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(ShellSocketHandler.class);
    private static final int CHUNK = 16 * 1024;

    private final ShellSessions sessions;
    private final JsonMapper json = JsonMapper.builder().build();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();

    private final CommandPolicy policy;
    private final io.shellogue.auth.AuditService audit;
    private final io.shellogue.visual.Visualiser visualiser;
    private final TerminalPrograms terminalPrograms;
    private final Transcript transcript;

    ShellSocketHandler(ShellSessions sessions, CommandPolicy policy, io.shellogue.auth.AuditService audit,
                       io.shellogue.visual.Visualiser visualiser, TerminalPrograms terminalPrograms, Transcript transcript) {
        this.transcript = transcript;
        this.visualiser = visualiser;
        this.terminalPrograms = terminalPrograms;
        this.sessions = sessions;
        this.policy = policy;
        this.audit = audit;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession raw) {
        // A client that stops reading is cut off rather than buffered without limit.
        raw.getAttributes().put("out", new ConcurrentWebSocketSessionDecorator(raw, 10_000, 2 * 1024 * 1024));
    }

    @Override
    protected void handleTextMessage(WebSocketSession raw, TextMessage message) {
        var out = (ConcurrentWebSocketSessionDecorator) raw.getAttributes().get("out");
        String user = raw.getPrincipal() == null ? null : raw.getPrincipal().getName();
        if (user == null) { close(raw, CloseStatus.POLICY_VIOLATION); return; }
        JsonNode m;
        try {
            m = json.readTree(message.getPayload());
        } catch (RuntimeException e) {
            send(out, java.util.Map.of("t", "error", "message", "Malformed message."));
            return;
        }
        String type = m.path("t").asString("");
        String conv = m.path("conv").asString("");
        String id = m.path("id").asString("");
        String ip = io.shellogue.auth.ClientIp.pick(raw.getHandshakeHeaders().getFirst("X-Forwarded-For"),
                raw.getRemoteAddress() instanceof java.net.InetSocketAddress a && a.getAddress() != null ? a.getAddress().getHostAddress() : "");
        workers.submit(() -> {
            ShellSession current = null;
            try {
                ShellSession s = sessions.forUser(user, UUID.fromString(conv));
                current = s;
                switch (type) {
                    case "attach" -> {
                        boolean fresh = s.ensureOpen();
                        if (fresh) audit.record(user, "shell.open", s.account() + "@" + s.host().name(), "conversation " + conv, ip);
                        send(out, java.util.Map.of("t", "attached", "conv", conv, "fresh", fresh, "cwd", s.cwd()));
                    }
                    case "run" -> {
                        String cmd = m.path("cmd").asString("");
                        try {
                            policy.check(cmd);
                        } catch (IllegalArgumentException refused) {
                            audit.record(user, "command.refused", s.account() + "@" + s.host().name(), cmd, ip);
                            throw refused;
                        }
                        // A full-screen program cannot work here (there is no terminal), so say so instead of running it and
                        // leaving the user with a hang or a cryptic error. "force" is the user choosing to run it anyway.
                        if (!m.path("force").asBoolean(false)) {
                            var call = TerminalNeeds.parse(cmd);
                            if (call.isPresent()) {
                                boolean listed = TerminalNeeds.needsTerminal(call.get());
                                if (listed || terminalPrograms.known(s.host().id(), call.get().program())) {
                                    send(out, java.util.Map.of("t", "needs-terminal", "conv", conv, "id", id, "program", call.get().program(), "learned", !listed));
                                    break;
                                }
                            }
                        }
                        // Written before the command runs: if the audit log cannot be written, the command does not run.
                        audit.record(user, "command.run", s.account() + "@" + s.host().name(), cmd, ip);
                        // Kept (up to what the page keeps) so a recipe can turn it into a dataset when the command ends.
                        final StringBuilder captured = new StringBuilder();
                        final boolean[] tooLong = { false };
                        s.execute(cmd, new ShellSession.Listener() {
                        @Override public void output(String text) {
                            if (!tooLong[0]) {
                                if (captured.length() + text.length() > io.shellogue.visual.Visualiser.MAX_OUTPUT) tooLong[0] = true;
                                else captured.append(text);
                            }
                            for (int i = 0; i < text.length(); i += CHUNK) {
                                send(out, java.util.Map.of("t", "out", "conv", conv, "id", id, "data", text.substring(i, Math.min(text.length(), i + CHUNK))));
                            }
                        }
                        @Override public void finished(int exit, String cwd, long millis, String note) {
                            var end = new java.util.LinkedHashMap<String, Object>();
                            end.put("t", "end"); end.put("conv", conv); end.put("id", id); end.put("exit", exit);
                            end.put("cwd", cwd); end.put("ms", millis); end.put("note", note == null ? "" : note);
                            var dataset = tooLong[0] ? null : dataset(cmd, captured.toString());
                            if (dataset != null) end.put("dataset", dataset);
                            if (!tooLong[0]) needsTerminal(cmd, exit, captured.toString(), s, user, ip).ifPresent(n -> end.put("needsTerminal", n));
                            send(out, end);
                            transcript.recordCommand(UUID.fromString(conv), cmd, captured.toString(), exit, cwd, millis);
                        }
                        });
                    }
                    case "interrupt" -> {
                        audit.record(user, "command.interrupt", s.account() + "@" + s.host().name(), "", ip);
                        s.interrupt();
                    }
                    default -> send(out, java.util.Map.of("t", "error", "conv", conv, "id", id, "message", "Unknown message."));
                }
            } catch (SshFailure e) {
                if (current != null) audit.recordQuietly(user, "shell.failed", current.account() + "@" + current.host().name(), e.kind().name() + ": " + e.getMessage(), ip);
                send(out, java.util.Map.of("t", "error", "conv", conv, "id", id, "kind", e.kind().name(), "message", e.getMessage()));
            } catch (IllegalArgumentException | IllegalStateException e) {
                send(out, java.util.Map.of("t", "error", "conv", conv, "id", id, "message", e.getMessage() == null ? "Request refused." : e.getMessage()));
            } catch (RuntimeException e) {
                log.warn("shell message failed", e);
                send(out, java.util.Map.of("t", "error", "conv", conv, "id", id, "message", "Something went wrong."));
            }
        });
    }

    /**
     * After a failure whose output says the program needed a terminal: remember that for this host (unless the program is one
     * whose need depends on how it is called) and tell the page, which offers to open a terminal. Never fails the command.
     */
    private java.util.Optional<java.util.Map<String, Object>> needsTerminal(String cmd, int exit, String output, ShellSession s, String user, String ip) {
        try {
            var call = TerminalNeeds.parse(cmd);
            if (call.isEmpty()) return java.util.Optional.empty();
            var evidence = TerminalNeeds.evidence(exit, output);
            if (evidence.isEmpty()) return java.util.Optional.empty();
            String program = call.get().program();
            boolean learn = TerminalNeeds.learnable(program);
            if (learn && terminalPrograms.learn(s.host().id(), program, evidence.get())) {
                audit.recordQuietly(user, "terminal.learned", s.account() + "@" + s.host().name(), program + ": " + evidence.get(), ip);
            }
            return java.util.Optional.of(java.util.Map.of("program", program, "evidence", evidence.get(), "learned", learn));
        } catch (RuntimeException e) {
            log.debug("terminal detection failed: {}", e.toString());
            return java.util.Optional.empty();
        }
    }

    /** What a recipe makes of this command's output, or null: then the page just shows the text. Never fails the command. */
    private JsonNode dataset(String cmd, String output) {
        try {
            JsonNode ds = visualiser.visualise(cmd, io.shellogue.visual.OutputSanitizer.clean(output));
            return ds != null && ds.toString().length() < 700_000 ? ds : null;
        } catch (RuntimeException e) {
            log.debug("visualisation failed: {}", e.toString());
            return null;
        }
    }

    private void send(ConcurrentWebSocketSessionDecorator out, java.util.Map<String, ?> payload) {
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
        // Shells stay attached to their conversation so a reload can pick them up; the idle reaper ends them.
    }
}
