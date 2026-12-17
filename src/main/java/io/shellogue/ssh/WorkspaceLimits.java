package io.shellogue.ssh;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * How many chats and terminals a user may have open on one host account, and in all, and how long a terminal may run
 * with nobody looking at it. Settings, not constants, so they can be tuned without a release. Demo accounts get less:
 * they share a small pool of sandbox machines.
 */
@Component
public class WorkspaceLimits {

    private final int terminalsPerHostAccount;
    private final int terminalsPerUser;
    private final int terminalsPerDemoUser;
    private final Duration detachedFor;
    private final int chatsPerHostAccount;
    private final int chatsPerDemoUser;

    WorkspaceLimits(@Value("${shellogue.terminals.max-per-host-account:4}") int terminalsPerHostAccount,
                    @Value("${shellogue.terminals.max-per-user:8}") int terminalsPerUser,
                    @Value("${shellogue.terminals.max-per-demo-user:2}") int terminalsPerDemoUser,
                    @Value("${shellogue.terminals.detached-minutes:15}") long detachedMinutes,
                    @Value("${shellogue.chats.max-per-host-account:6}") int chatsPerHostAccount,
                    @Value("${shellogue.chats.max-per-demo-user:2}") int chatsPerDemoUser) {
        this.terminalsPerHostAccount = Math.max(1, terminalsPerHostAccount);
        this.terminalsPerUser = Math.max(1, terminalsPerUser);
        this.terminalsPerDemoUser = Math.max(1, terminalsPerDemoUser);
        this.detachedFor = Duration.ofMinutes(Math.max(1, detachedMinutes));
        this.chatsPerHostAccount = Math.max(1, chatsPerHostAccount);
        this.chatsPerDemoUser = Math.max(1, chatsPerDemoUser);
    }

    /** Terminals open at once on one host account. A demo account's whole allowance also caps this. */
    public int terminalsPerHostAccount(boolean demo) { return demo ? Math.min(terminalsPerDemoUser, terminalsPerHostAccount) : terminalsPerHostAccount; }

    /** Terminals open at once across all of a user's host accounts. */
    public int terminalsPerUser(boolean demo) { return demo ? Math.min(terminalsPerDemoUser, terminalsPerUser) : terminalsPerUser; }

    /** Chats (conversations) on one host account. */
    public int chatsPerHostAccount(boolean demo) { return demo ? Math.min(chatsPerDemoUser, chatsPerHostAccount) : chatsPerHostAccount; }

    public Duration detachedFor() { return detachedFor; }
}
