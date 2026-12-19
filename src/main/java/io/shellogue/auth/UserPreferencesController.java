package io.shellogue.auth;

import java.security.Principal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The user's own switches (visualisation, AI on, AI context), for the page to restore after a reload, an update or a new
 * sign-in. Only the signed-in user's own row, only the three known names, only true or false; each change is audited
 * and limited per user.
 */
@RestController
class UserPreferencesController {

    private final UserPreferences preferences;
    private final AuditService audit;
    private final RateLimiter limiter = new RateLimiter(60, Duration.ofMinutes(1));

    UserPreferencesController(UserPreferences preferences, AuditService audit) {
        this.preferences = preferences;
        this.audit = audit;
    }

    @GetMapping("/api/preferences")
    Map<String, Boolean> all(Principal p) { return preferences.forUser(p.getName()); }

    @PutMapping("/api/preferences")
    ResponseEntity<Void> set(Principal p, @RequestBody Map<String, Object> body) {
        if (body == null || body.isEmpty()) return ResponseEntity.badRequest().build();
        Map<String, Boolean> changes = new LinkedHashMap<>();
        for (var e : body.entrySet()) {
            if (!UserPreferences.COLUMNS.containsKey(e.getKey()) || !(e.getValue() instanceof Boolean b)) return ResponseEntity.badRequest().build();
            changes.put(e.getKey(), b);
        }
        if (!limiter.tryAcquire(p.getName())) return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        preferences.set(p.getName(), changes);
        audit.record(p.getName(), "preference.set", "user", changes.toString().replaceAll("[{}]", ""));
        return ResponseEntity.noContent().build();
    }
}
