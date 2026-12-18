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

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DemoController.class);

    private final DemoSandboxService demo;
    private final AppUserRepository users;

    DemoController(DemoSandboxService demo, AppUserRepository users) {
        this.demo = demo;
        this.users = users;
    }

    /** Any enabled account may use demo machines: demo visitors, and registered users and administrators who want to try one. */
    private AppUser demoUser(Principal p) {
        return users.findByUsernameIgnoreCase(p.getName()).filter(AppUser::enabled)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "Demo machines are not available for this account."));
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

    /** 200 with the host when a machine is ready; 202 with a queue position when every machine is in use (ask again). */
    @PostMapping("/api/demo/{image}/start")
    ResponseEntity<Map<String, Object>> start(Principal p, @PathVariable String image) {
        return run(p, image, false);
    }

    @PostMapping("/api/demo/{image}/reset")
    ResponseEntity<Map<String, Object>> reset(Principal p, @PathVariable String image) {
        return run(p, image, true);
    }

    /** Leave the queue. */
    @PostMapping("/api/demo/cancel")
    Map<String, Object> cancel(Principal p) {
        demo.cancelWaiting(demoUser(p));
        return Map.of("ok", true);
    }

    /** Errors carry a message fit for the visitor ({@code message}); nothing else about the failure is exposed. */
    private ResponseEntity<Map<String, Object>> run(Principal p, String image, boolean reset) {
        AppUser u = demoUser(p);
        try {
            DemoSandboxService.Start s = reset ? demo.restart(u, image) : demo.start(u, image);
            if (s instanceof DemoSandboxService.Waiting w) {
                return ResponseEntity.accepted().body(Map.of("queued", true, "position", w.position(),
                        "message", "We are at capacity. Please wait: we will connect you as soon as a machine is free."));
            }
            Host h = ((DemoSandboxService.Ready) s).host();
            return ResponseEntity.ok(Map.of("host", h.name(), "account", DemoSandboxService.ACCOUNT));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", String.valueOf(e.getMessage())));
        } catch (DemoSandboxService.SandboxUnavailable e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", String.valueOf(e.getMessage())));
        } catch (SshFailure e) {
            // Can't reach or log in to the sandbox VM: an operator problem, not something to explain to a visitor. /admin/demo shows why.
            log.warn("demo sandbox unavailable for {}: {}", u.username(), e.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("message", "Demo machines are not available right now. Please try again later."));
        }
    }
}
