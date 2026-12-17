package io.shellogue.ssh;

import java.security.Principal;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import io.shellogue.auth.AuditService;
import io.shellogue.auth.ClientIp;
import io.shellogue.auth.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;

/**
 * /man and /info: a manual page or Info node from the host of one of the user's conversations, for the side panel.
 * It is a POST (so it needs the CSRF token) because it connects to a host. Access is checked as for the shell, the request
 * is limited per user and written to the audit log before anything runs, and only a fixed read-only command is run.
 * Restricted mode does not block it: nothing the user typed reaches a shell, only a checked word.
 */
@RestController
public class HelpController {

    private final ShellSessions sessions;
    private final HelpService help;
    private final AuditService audit;
    private final RateLimiter limiter = new RateLimiter(30, Duration.ofMinutes(1));

    HelpController(ShellSessions sessions, HelpService help, AuditService audit) {
        this.sessions = sessions;
        this.help = help;
        this.audit = audit;
    }

    public record Body(String conv, String kind, String topic, String section, String manual, String node, Integer cols) { }

    @PostMapping("/api/help")
    ResponseEntity<Map<String, Object>> help(Principal p, HttpServletRequest http, @RequestBody Body b) {
        UUID conv;
        try {
            conv = UUID.fromString(b.conv() == null ? "" : b.conv());
        } catch (IllegalArgumentException e) {
            return refuse(HttpStatus.BAD_REQUEST, "No such conversation.");
        }
        var request = new HelpService.Request(b.kind(), b.topic(), b.section(), b.manual(), b.node(), b.cols());
        try {
            help.command(request); // checked before anything is recorded or connected
        } catch (HelpService.Invalid e) {
            return refuse(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        if (!limiter.tryAcquire(p.getName())) return refuse(HttpStatus.TOO_MANY_REQUESTS, "Too many manual requests. Wait a moment.");
        try {
            ShellSession s = sessions.forUser(p.getName(), conv);
            String ip = ClientIp.pick(http.getHeader("X-Forwarded-For"), http.getRemoteAddr());
            audit.record(p.getName(), "help.view", s.account() + "@" + s.host().name(), help.describe(request), ip);
            return ResponseEntity.ok(help.fetch(s, request));
        } catch (SshFailure e) {
            return refuse(e.kind() == SshFailure.Kind.NO_ACCESS ? HttpStatus.FORBIDDEN : HttpStatus.BAD_GATEWAY, e.getMessage());
        }
    }

    private static ResponseEntity<Map<String, Object>> refuse(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("message", message));
    }
}
