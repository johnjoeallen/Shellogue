package io.shellogue.ssh;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * How many terminals one conversation and one user may have open, and how long one may run with nobody looking at it.
 * Settings, not constants, so they can be tuned without a release. Demo accounts get less: they share a small pool of
 * sandbox machines.
 */
@Component
public class TerminalLimits {

    private final int perConversation;
    private final int perUser;
    private final int perDemoUser;
    private final Duration detachedFor;

    TerminalLimits(@Value("${shellogue.terminals.max-per-conversation:4}") int perConversation,
                   @Value("${shellogue.terminals.max-per-user:8}") int perUser,
                   @Value("${shellogue.terminals.max-per-demo-user:2}") int perDemoUser,
                   @Value("${shellogue.terminals.detached-minutes:15}") long detachedMinutes) {
        this.perConversation = Math.max(1, perConversation);
        this.perUser = Math.max(1, perUser);
        this.perDemoUser = Math.max(1, perDemoUser);
        this.detachedFor = Duration.ofMinutes(Math.max(1, detachedMinutes));
    }

    public int perConversation() { return perConversation; }

    /** The cap across all of one user's conversations; a demo account's is also the cap for its one conversation. */
    public int perUser(boolean demo) { return demo ? Math.min(perDemoUser, perUser) : perUser; }

    public Duration detachedFor() { return detachedFor; }
}
