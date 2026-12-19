package io.shellogue.ai;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import io.shellogue.auth.AuditService;
import io.shellogue.auth.ClientIp;
import io.shellogue.visual.OutputSanitizer;
import io.shellogue.visual.Visualiser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

/**
 * POST /api/ai: one question for the assistant. A POST with the CSRF token, signed in, and nothing else is trusted from
 * the request: the redaction and size limits are applied here, whatever the page sent.
 *
 * <p>The answer is streamed to the page as it is written, as server-sent events, so a slow service never leaves the
 * connection silent long enough for a proxy to cut it. Anything wrong with the question itself (not signed in, too
 * long, over a limit) is an ordinary error status before the stream starts. Once the question is on its way, trouble
 * arrives as an {@code error} event instead. The events are {@code start}, any number of {@code delta}, and then one
 * {@code done} or {@code error}; the done event carries the answer drawn as a document, which a model cannot make run
 * anything. Audited by host and size, never content.
 */
@RestController
class AiController {

    private static final Logger log = LoggerFactory.getLogger(AiController.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** How often a comment line is sent while the service is quiet, so no proxy sees an idle connection. */
    private static final long KEEPALIVE_SECONDS = 10;

    record Item(String command, String output, Integer exit) { }

    record Earlier(String question, String answer) { }

    record Request(String question, Boolean shell, String host, List<Item> history, List<Earlier> chat, String conversation) { }

    private record Sending(AiService.Sent sent, String endpoint, String model) { }

    private record Piece(String text) { }

    private final AiService ai;
    private final Visualiser visual;
    private final AuditService audit;
    private final io.shellogue.ssh.Transcript transcript;

    AiController(AiService ai, Visualiser visual, AuditService audit, io.shellogue.ssh.Transcript transcript) {
        this.transcript = transcript;
        this.ai = ai;
        this.visual = visual;
        this.audit = audit;
    }

    /** Whether the assistant is available and where questions go, so the page can say so before anyone asks. Never the key. */
    @GetMapping("/api/ai")
    Map<String, Object> status(Principal p) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("available", ai.enabled());
        if (!ai.enabled()) s.put("reason", ai.setupProblem());
        if (ai.enabled()) {
            s.put("endpoint", ai.endpoint());
            s.put("model", ai.model());
            Integer left = ai.demoRemaining(p.getName());
            if (left != null) { s.put("demoLimit", ai.demoLimit()); s.put("remaining", left); }
        }
        return s;
    }

    @PostMapping("/api/ai")
    void ask(Principal p, HttpServletRequest http, HttpServletResponse res, @RequestBody Request body) throws IOException {
        if (!ai.enabled()) {
            fail(res, HttpStatus.NOT_FOUND, AiFailure.Kind.NOT_CONFIGURED, "The AI assistant is not set up on this server.");
            return;
        }
        boolean shell = Boolean.TRUE.equals(body.shell());
        List<AiService.Turn> turns = new ArrayList<>();
        if (shell && body.history() != null) {
            for (Item i : body.history()) turns.add(new AiService.Turn(i.command(), i.output(), i.exit()));
        }
        List<AiService.Exchange> chat = new ArrayList<>();
        if (body.chat() != null) for (Earlier e : body.chat()) chat.add(new AiService.Exchange(e.question(), e.answer()));
        String host = body.host() == null ? "" : body.host();
        String user = p.getName();
        String ip = ClientIp.of(http);
        int questionChars = body.question() == null ? 0 : body.question().strip().length();

        // The question is answered on its own thread and its events come back through a queue, so this one can keep the
        // connection alive while the service is quiet and notice when the page has gone away.
        BlockingQueue<Object> events = new LinkedBlockingQueue<>();
        AtomicBoolean gone = new AtomicBoolean();
        Thread.ofVirtual().name("ai-ask").start(() -> {
            try {
                events.add(ai.ask(user, shell, host, body.question(), chat, turns, new AiService.Listener() {
                    @Override public void sending(AiService.Sent sent, String endpoint, String model) {
                        audit.recordQuietly(user, "ai.ask", host.isBlank() ? "-" : host,
                                "chat " + sent.exchanges() + " earlier; shell " + (sent.shell() ? sent.commands() + " commands, " + sent.bytes() + " bytes" : "none")
                                        + (sent.help().isEmpty() ? "" : "; Shellogue help " + sent.help())
                                        + "; question " + questionChars + " chars", ip);
                        events.add(new Sending(sent, endpoint, model));
                    }

                    @Override public void delta(String text) {
                        if (gone.get()) throw new CancellationException("the page went away");
                        events.add(new Piece(text));
                    }
                }));
            } catch (AiFailure f) {
                events.add(f);
            } catch (CancellationException c) {
                // nobody is listening any more
            } catch (RuntimeException e) {
                log.warn("AI question failed: {}", e.getClass().getSimpleName());
                events.add(new AiFailure(AiFailure.Kind.PROVIDER, "The AI service could not answer."));
            }
        });

        OutputStream out = null;
        try {
            while (true) {
                Object event = events.poll(KEEPALIVE_SECONDS, TimeUnit.SECONDS);
                if (event == null) {
                    if (out != null) { out.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8)); res.flushBuffer(); }
                    continue;
                }
                if (event instanceof Sending s) {
                    res.setStatus(200);
                    res.setContentType("text/event-stream");
                    res.setCharacterEncoding("UTF-8");
                    res.setHeader("Cache-Control", "no-cache, no-transform");
                    res.setHeader("X-Accel-Buffering", "no"); // a proxy that honours it passes each piece straight on
                    out = res.getOutputStream();
                    send(out, res, "start", Map.of("sent", sentJson(s.sent()), "provider", Map.of("endpoint", s.endpoint(), "model", s.model())));
                } else if (event instanceof Piece piece) {
                    send(out, res, "delta", Map.of("text", piece.text()));
                } else if (event instanceof AiService.Answer a) {
                    Map<String, Object> done = new LinkedHashMap<>();
                    done.put("dataset", visual.visualise("cat answer.md", OutputSanitizer.clean(a.text())));
                    done.put("text", a.text());
                    done.put("commands", a.commands());
                    done.put("sent", sentJson(a.sent()));
                    done.put("provider", Map.of("endpoint", a.endpoint(), "model", a.model()));
                    if (a.remaining() != null) done.put("remaining", a.remaining());
                    send(out, res, "done", done);
                    transcript.recordAi(user, conversationId(body.conversation()), body.question(), a.text(), a.commands());
                    return;
                } else if (event instanceof AiFailure f) {
                    if (out == null) fail(res, statusOf(f.kind), f.kind, f.getMessage());
                    else send(out, res, "error", Map.of("kind", f.kind.name().toLowerCase(), "message", f.getMessage()));
                    return;
                }
            }
        } catch (IOException e) {
            gone.set(true); // the page closed the connection: stop asking the service on the next piece
        } catch (InterruptedException e) {
            gone.set(true);
            Thread.currentThread().interrupt();
        }
    }

    private static Map<String, Object> sentJson(AiService.Sent s) {
        return Map.of("exchanges", s.exchanges(), "shell", s.shell(), "commands", s.commands(), "bytes", s.bytes(), "help", s.help());
    }

    private static HttpStatus statusOf(AiFailure.Kind kind) {
        return switch (kind) {
            case NOT_CONFIGURED -> HttpStatus.NOT_FOUND;
            case LIMIT, BUSY -> HttpStatus.TOO_MANY_REQUESTS;
            case BAD_REQUEST -> HttpStatus.BAD_REQUEST;
            case TIMEOUT -> HttpStatus.GATEWAY_TIMEOUT;
            case PROVIDER -> HttpStatus.BAD_GATEWAY;
        };
    }

    private static void send(OutputStream out, HttpServletResponse res, String name, Map<String, Object> data) throws IOException {
        out.write(("event: " + name + "\ndata: " + JSON.writeValueAsString(data) + "\n\n").getBytes(StandardCharsets.UTF_8));
        res.flushBuffer();
    }

    private static void fail(HttpServletResponse res, HttpStatus status, AiFailure.Kind kind, String message) throws IOException {
        res.setStatus(status.value());
        res.setContentType("application/json");
        res.setCharacterEncoding("UTF-8");
        res.getOutputStream().write(JSON.writeValueAsString(Map.of("kind", kind.name().toLowerCase(), "message", message)).getBytes(StandardCharsets.UTF_8));
    }

    private static java.util.UUID conversationId(String s) {
        try {
            return s == null || s.isBlank() ? null : java.util.UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
