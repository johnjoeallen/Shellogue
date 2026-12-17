package io.shellogue.ssh;

import java.security.Principal;
import java.util.List;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import io.shellogue.auth.AppUser;
import io.shellogue.auth.AppUserRepository;

/** The "Demo machines" section: one button per image. Exists only when demo sandboxes are enabled. */
@RestController
@ConditionalOnProperty(name = "shellogue.demo.enabled", havingValue = "true")
class DemoController {

    private final DemoSandboxService demo;
    private final AppUserRepository users;

    DemoController(DemoSandboxService demo, AppUserRepository users) {
        this.demo = demo;
        this.users = users;
    }

    private AppUser demoUser(Principal p) {
        return users.findByUsernameIgnoreCase(p.getName()).filter(AppUser::enabled).filter(AppUser::demo)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Demo machines are for demo users."));
    }

    @GetMapping("/api/demo")
    Map<String, Object> list(Principal p) {
        AppUser u = demoUser(p);
        List<Map<String, Object>> images = demo.images().stream()
                .map(i -> Map.<String, Object>of("key", i.key(), "label", i.label(),
                        "host", demo.existing(u.id(), i.key()).map(Host::name).orElse("")))
                .toList();
        return Map.of("images", images);
    }

    @PostMapping("/api/demo/{image}/start")
    ResponseEntity<Map<String, Object>> start(Principal p, @PathVariable String image) {
        return run(p, image, false);
    }

    @PostMapping("/api/demo/{image}/reset")
    ResponseEntity<Map<String, Object>> reset(Principal p, @PathVariable String image) {
        return run(p, image, true);
    }

    /** Errors carry a message fit for the visitor ({@code message}); nothing else about the failure is exposed. */
    private ResponseEntity<Map<String, Object>> run(Principal p, String image, boolean reset) {
        AppUser u = demoUser(p);
        try {
            Host h = reset ? demo.reset(u, image) : demo.provision(u, image);
            return ResponseEntity.ok(Map.of("host", h.name(), "account", DemoSandboxService.ACCOUNT));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", String.valueOf(e.getMessage())));
        } catch (DemoSandboxService.SandboxUnavailable | SshFailure e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", String.valueOf(e.getMessage())));
        }
    }
}
