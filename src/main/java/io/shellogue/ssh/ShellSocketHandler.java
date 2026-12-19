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
 * The browser's channel to its shells. Messages: attach, run, interrupt, live-start, live-stop, refresh (browser to server) and
 * attached, out, end, live-started, refreshed, refresh-skipped, live-ended, error (server to browser). Authorisation is checked on every message, not just when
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

    /** How often a live panel is refreshed, as far as the page is told; the server holds it to at least {@link #LIVE_MIN_MS}. */
    static final long LIVE_INTERVAL_MS = 5_000;
    static final long LIVE_MIN_MS = 2_000;
    /** A live panel ends by itself after this long, so one left open in a forgotten tab does not run for ever. */
    static final long LIVE_TTL_MS = 10 * 60_000;
    private volatile long liveTtlMs = LIVE_TTL_MS;

    /** For tests: how long an unpinned live panel runs. */
    void liveTtl(long ms) { liveTtlMs = ms; }
    private static final int LIVE_MAX_PER_USER = 5;

    /** A command that ran, with where it ran: all a live panel may repeat. Only commands that passed the policy and were audited get here. */
    private record Ran(String user, String cmd, String cwd) { }

    private static final class Live {
        final String key, user, conv, id, cmd, cwd, target, ip, socket;
        final long startedAt = System.currentTimeMillis();
        volatile long lastAt;
        volatile int count;
        volatile boolean pinned; // a pinned panel is on a dashboard someone is looking at: the time limit does not apply
        Live(String key, String user, String conv, String id, Ran ran, String target, String ip, String socket) {
            this.key = key; this.user = user; this.conv = conv; this.id = id; this.cmd = ran.cmd(); this.cwd = ran.cwd(); this.target = target; this.ip = ip; this.socket = socket;
        }
    }

    private final java.util.Map<String, Ran> ran = java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Ran> e) { return size() > 300; }
    });
    private final java.util.Map<String, Live> live = new java.util.concurrent.ConcurrentHashMap<>();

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
                        // A recipe may need the command run a little differently (top's width); the log says exactly what ran.
                        var env = visualiser.environmentFor(cmd);
                        audit.record(user, "command.run", s.account() + "@" + s.host().name(), cmd + (env.isEmpty() ? "" : " (run with " + env.toString().replaceAll("[{}]", "").replace(", ", " ") + ")"), ip);
                        ran.put(user + "|" + conv + "|" + id, new Ran(user, cmd, s.cwd()));
                        // Kept (up to what the page keeps) so a recipe can turn it into a dataset when the command ends.
                        final StringBuilder captured = new StringBuilder();
                        final boolean[] tooLong = { false };
                        s.execute(io.shellogue.visual.Visualiser.withEnvironment(cmd, env), new ShellSession.Listener() {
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
                    case "live-start" -> {
                        Ran r = ran.get(user + "|" + conv + "|" + id);
                        if (r == null) throw new IllegalArgumentException("That command can no longer be made live. Run it again.");
                        policy.check(r.cmd());
                        String key = user + "|" + conv + "|" + id;
                        if (!live.containsKey(key) && live.values().stream().filter(l -> l.user.equals(user)).count() >= LIVE_MAX_PER_USER) {
                            throw new IllegalArgumentException("Too many live panels. Stop one first.");
                        }
                        String target = s.account() + "@" + s.host().name();
                        Live l = new Live(key, user, conv, id, r, target, ip, raw.getId());
                        if (live.putIfAbsent(key, l) == null) {
                            audit.record(user, "command.live.start", target, r.cmd() + " (every " + LIVE_INTERVAL_MS / 1000 + "s, for up to " + LIVE_TTL_MS / 60_000 + " min unless pinned)", ip);
                        }
                        send(out, java.util.Map.of("t", "live-started", "conv", conv, "id", id, "interval", LIVE_INTERVAL_MS, "ttl", LIVE_TTL_MS));
                    }
                    case "live-stop" -> stopLive(user + "|" + conv + "|" + id, "stopped", out);
                    case "refresh" -> refresh(user, conv, id, s, out, m.path("pinned").asBoolean(false), ip);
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

    /** Runs a live panel's command again and sends the whole new output. Not audited each time: the start of the live panel was. */
    private void refresh(String user, String conv, String id, ShellSession s, ConcurrentWebSocketSessionDecorator out, boolean pinned, String ip) {
        String key = user + "|" + conv + "|" + id;
        Live l = live.get(key);
        if (l == null) { send(out, java.util.Map.of("t", "live-ended", "conv", conv, "id", id, "reason", "not live")); return; }
        long now = System.currentTimeMillis();
        if (pinned && !l.pinned) audit.record(user, "command.live.pin", l.target, l.cmd + " (pinned: no time limit while the dashboard is open)", ip);
        l.pinned = pinned;
        if (!l.pinned && now - l.startedAt > liveTtlMs) { stopLive(key, "time limit", out); return; }
        if (now - l.lastAt < LIVE_MIN_MS) { send(out, java.util.Map.of("t", "refresh-skipped", "conv", conv, "id", id, "reason", "too soon")); return; }
        policy.check(l.cmd);
        l.lastAt = now;
        final StringBuilder captured = new StringBuilder();
        final boolean[] tooLong = { false };
        String wrapped = (l.cwd == null || l.cwd.isBlank() ? "" : "cd '" + l.cwd.replace("'", "'\\''") + "' || exit 1\n") + io.shellogue.visual.Visualiser.withEnvironment(l.cmd, visualiser.environmentFor(l.cmd));
        try {
            s.execute("(\n" + wrapped + "\n)", new ShellSession.Listener() {
                @Override public void output(String text) {
                    if (tooLong[0]) return;
                    if (captured.length() + text.length() > io.shellogue.visual.Visualiser.MAX_OUTPUT) tooLong[0] = true;
                    else captured.append(text);
                }
                @Override public void finished(int exit, String cwd, long millis, String note) {
                    l.count++;
                    var end = new java.util.LinkedHashMap<String, Object>();
                    end.put("t", "refreshed"); end.put("conv", conv); end.put("id", id); end.put("exit", exit); end.put("ms", millis);
                    end.put("at", System.currentTimeMillis()); end.put("truncated", tooLong[0]);
                    end.put("data", tooLong[0] ? "" : captured.toString());
                    var dataset = tooLong[0] ? null : dataset(l.cmd, captured.toString());
                    if (dataset != null) end.put("dataset", dataset);
                    send(out, end);
                }
            });
        } catch (IllegalStateException busy) { // the user is running something else just now: skip this round
            send(out, java.util.Map.of("t", "refresh-skipped", "conv", conv, "id", id, "reason", "busy"));
        }
    }

    private void stopLive(String key, String reason, ConcurrentWebSocketSessionDecorator out) {
        Live l = live.remove(key);
        if (l == null) return;
        audit.recordQuietly(l.user, "command.live.stop", l.target, l.cmd + " (" + reason + " after " + l.count + " refreshes)", l.ip);
        if (out != null) send(out, java.util.Map.of("t", "live-ended", "conv", l.conv, "id", l.id, "reason", reason, "count", l.count));
    }

    private static void close(WebSocketSession s, CloseStatus status) {
        try { s.close(status); } catch (IOException ignored) { }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        // Shells stay attached to their conversation so a reload can pick them up; the idle reaper ends them.
        // A live panel does not outlive the page that asked for it.
        for (Live l : java.util.List.copyOf(live.values())) if (l.socket.equals(session.getId())) stopLive(l.key, "connection closed", null);
    }
}
