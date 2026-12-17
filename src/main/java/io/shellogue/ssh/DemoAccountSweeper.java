package io.shellogue.ssh;

import java.time.Instant;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.shellogue.auth.AppUser;
import io.shellogue.auth.AppUserRepository;
import io.shellogue.auth.AuditService;

/**
 * Ends self-service demo accounts when their time is up: their shells are closed, their sandboxes are destroyed and
 * the account is deleted. An account is also unusable the moment it expires, so a late sweep never extends a demo.
 */
@Component
@ConditionalOnProperty(name = "shellogue.demo.enabled", havingValue = "true")
class DemoAccountSweeper {

    private final AppUserRepository users;
    private final DemoSandboxService demo;
    private final AuditService audit;

    DemoAccountSweeper(AppUserRepository users, DemoSandboxService demo, AuditService audit) {
        this.users = users;
        this.demo = demo;
        this.audit = audit;
    }

    @Scheduled(fixedDelayString = "${shellogue.demo.sweep-interval:60s}")
    void sweep() {
        for (AppUser u : users.findAllByDemoTrueAndExpiresAtBefore(Instant.now())) {
            demo.retire(u);
            users.delete(u);
            audit.recordQuietly("system", "demo.expire", u.username(), "demo account ended", null);
        }
    }
}
