package io.shellogue.ai;

import java.security.Principal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import io.shellogue.auth.AuditService;
import io.shellogue.auth.ClientIp;
import io.shellogue.visual.OutputSanitizer;
import io.shellogue.visual.Visualiser;
import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.JsonNode;

/**
 * POST /api/ai: one question for the assistant. A POST with the CSRF token, signed in, and nothing else is trusted from
 * the request: the redaction and size limits are applied here, whatever the page sent. The answer is markdown, drawn
 * by the page like any other document, so a model cannot make the page run anything. Audited by host and size, never content.
 */
@RestController
class AiController {

    record Item(String command, String output, Integer exit) { }

    record Earlier(String question, String answer) { }

    record Request(String question, Boolean shell, String host, List<Item> history, List<Earlier> chat) { }

    private final AiService ai;
    private final Visualiser visual;
    private final AuditService audit;

    AiController(AiService ai, Visualiser visual, AuditService audit) {
        this.ai = ai;
        this.visual = visual;
        this.audit = audit;
    }

    /** Whether the assistant is available and where questions go, so the page can say so before anyone asks. Never the key. */
    @GetMapping("/api/ai")
    Map<String, Object> status(Principal p) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("available", ai.enabled());
        if (ai.enabled()) {
            s.put("endpoint", ai.endpoint());
            s.put("model", ai.model());
            Integer left = ai.demoRemaining(p.getName());
            if (left != null) { s.put("demoLimit", ai.demoLimit()); s.put("remaining", left); }
        }
        return s;
    }

    @PostMapping("/api/ai")
    ResponseEntity<Map<String, Object>> ask(Principal p, HttpServletRequest http, @RequestBody Request body) {
        if (!ai.enabled()) return error(HttpStatus.NOT_FOUND, AiFailure.Kind.NOT_CONFIGURED, "The AI assistant is not set up on this server.");
        boolean shell = Boolean.TRUE.equals(body.shell());
        List<AiService.Turn> turns = new ArrayList<>();
        if (shell && body.history() != null) {
            for (Item i : body.history()) turns.add(new AiService.Turn(i.command(), i.output(), i.exit()));
        }
        List<AiService.Exchange> chat = new ArrayList<>();
        if (body.chat() != null) for (Earlier e : body.chat()) chat.add(new AiService.Exchange(e.question(), e.answer()));
        String host = body.host() == null ? "" : body.host();
        try {
            AiService.Answer a = ai.ask(p.getName(), shell, host, body.question(), chat, turns);
            audit.recordQuietly(p.getName(), "ai.ask", host.isBlank() ? "-" : host,
                    "chat " + a.sent().exchanges() + " earlier; shell " + (a.sent().shell() ? a.sent().commands() + " commands, " + a.sent().bytes() + " bytes" : "none")
                            + "; question " + body.question().strip().length() + " chars", ClientIp.of(http));
            Map<String, Object> out = new LinkedHashMap<>();
            JsonNode doc = visual.visualise("cat answer.md", OutputSanitizer.clean(a.text()));
            out.put("dataset", doc);
            out.put("text", a.text());
            out.put("commands", a.commands());
            out.put("sent", Map.of("exchanges", a.sent().exchanges(), "shell", a.sent().shell(), "commands", a.sent().commands(), "bytes", a.sent().bytes()));
            out.put("provider", Map.of("endpoint", a.endpoint(), "model", a.model()));
            if (a.remaining() != null) out.put("remaining", a.remaining());
            return ResponseEntity.ok(out);
        } catch (AiFailure e) {
            HttpStatus status = switch (e.kind) {
                case NOT_CONFIGURED -> HttpStatus.NOT_FOUND;
                case LIMIT, BUSY -> HttpStatus.TOO_MANY_REQUESTS;
                case BAD_REQUEST -> HttpStatus.BAD_REQUEST;
                case TIMEOUT -> HttpStatus.GATEWAY_TIMEOUT;
                case PROVIDER -> HttpStatus.BAD_GATEWAY;
            };
            return error(status, e.kind, e.getMessage());
        }
    }

    private static ResponseEntity<Map<String, Object>> error(HttpStatus status, AiFailure.Kind kind, String message) {
        return ResponseEntity.status(status).body(Map.of("kind", kind.name().toLowerCase(), "message", message));
    }
}
