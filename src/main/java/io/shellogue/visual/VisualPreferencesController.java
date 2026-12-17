package io.shellogue.visual;

import io.shellogue.auth.AuditService;
import io.shellogue.auth.RateLimiter;
import java.security.Principal;
import java.time.Duration;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The user's own view choices, for the page to apply to new output. Only for the signed-in user's own row; a recipe must
 * exist and a view must be table or chart; changes are written to the audit log and limited per user.
 */
@RestController
class VisualPreferencesController {

    record Body(String view) { }

    private final VisualPreferences preferences;
    private final RecipeRegistry registry;
    private final AuditService audit;
    private final RateLimiter limiter = new RateLimiter(60, Duration.ofMinutes(1));

    VisualPreferencesController(VisualPreferences preferences, RecipeRegistry registry, AuditService audit) {
        this.preferences = preferences;
        this.registry = registry;
        this.audit = audit;
    }

    @GetMapping("/api/preferences/visual")
    Map<String, String> all(Principal p) { return preferences.forUser(p.getName()); }

    @PutMapping("/api/preferences/visual/{recipe}")
    ResponseEntity<Void> set(Principal p, @PathVariable String recipe, @RequestBody Body body) {
        if (body == null || body.view() == null || !VisualPreferences.VIEWS.contains(body.view())) return ResponseEntity.badRequest().build();
        if (!registry.ids().contains(recipe)) return ResponseEntity.notFound().build();
        if (!limiter.tryAcquire(p.getName())) return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        preferences.set(p.getName(), recipe, body.view());
        audit.record(p.getName(), "visual.preference.set", recipe, body.view());
        return ResponseEntity.noContent().build();
    }

    /** Forgets every choice: the recipes' own defaults apply again. */
    @DeleteMapping("/api/preferences/visual")
    ResponseEntity<Void> clear(Principal p) {
        if (!limiter.tryAcquire(p.getName())) return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build();
        int n = preferences.clear(p.getName(), null);
        audit.record(p.getName(), "visual.preference.clear", "all", n + " removed");
        return ResponseEntity.noContent().build();
    }
}
