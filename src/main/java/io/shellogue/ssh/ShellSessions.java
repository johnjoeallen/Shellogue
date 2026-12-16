package io.shellogue.ssh;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.annotation.PreDestroy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import io.shellogue.auth.AppUser;
import io.shellogue.auth.AppUserRepository;

/** The live shells, one per conversation. Every lookup re-checks that the user may still use the host. */
@Component
public class ShellSessions {

    static final Duration IDLE = Duration.ofMinutes(30);

    private final Map<UUID, ShellSession> byConversation = new ConcurrentHashMap<>();
    private final ConversationRepository conversations;
    private final HostRepository hosts;
    private final HostAccessRepository access;
    private final AppUserRepository users;
    private final SshConnector connector;

    ShellSessions(ConversationRepository conversations, HostRepository hosts, HostAccessRepository access,
                  AppUserRepository users, SshConnector connector) {
        this.conversations = conversations;
        this.hosts = hosts;
        this.access = access;
        this.users = users;
        this.connector = connector;
    }

    /** The session for this user's conversation, created on first use. Throws SshFailure(NO_ACCESS) if not permitted. */
    public ShellSession forUser(String username, UUID conversationId) {
        AppUser user = users.findByUsernameIgnoreCase(username).filter(AppUser::enabled)
                .orElseThrow(() -> new SshFailure(SshFailure.Kind.NO_ACCESS, "Your account is not available."));
        Conversation c = conversations.findById(conversationId).filter(x -> x.userId().equals(user.id()))
                .orElseThrow(() -> new SshFailure(SshFailure.Kind.NO_ACCESS, "No such conversation."));
        if (!access.existsById_HostIdAndId_UserIdAndId_Account(c.hostId(), user.id(), c.account())) {
            closeFor(user.id(), c.hostId(), c.account());
            throw new SshFailure(SshFailure.Kind.NO_ACCESS, "You no longer have access to " + c.account() + " on this host.");
        }
        Host host = hosts.findById(c.hostId()).orElseThrow(() -> new SshFailure(SshFailure.Kind.NO_ACCESS, "The host no longer exists."));
        return byConversation.computeIfAbsent(c.id(), k -> new ShellSession(host, c.account(), user.id(), connector));
    }

    public boolean exists(UUID conversationId) {
        ShellSession s = byConversation.get(conversationId);
        return s != null && s.attached();
    }

    public void closeFor(UUID userId, UUID hostId, String account) {
        byConversation.entrySet().removeIf(e -> {
            ShellSession s = e.getValue();
            if (s.userId().equals(userId) && s.host().id().equals(hostId) && s.account().equals(account)) { s.close(); return true; }
            return false;
        });
    }

    public void closeAccount(UUID hostId, String account) {
        byConversation.entrySet().removeIf(e -> {
            ShellSession s = e.getValue();
            if (s.host().id().equals(hostId) && s.account().equals(account)) { s.close(); return true; }
            return false;
        });
    }

    public void closeAllFor(UUID hostId) {
        byConversation.entrySet().removeIf(e -> {
            if (e.getValue().host().id().equals(hostId)) { e.getValue().close(); return true; }
            return false;
        });
    }

    @PreDestroy
    public void closeAll() {
        byConversation.values().forEach(ShellSession::close);
        byConversation.clear();
    }

    @Scheduled(fixedDelay = 60_000)
    void reapIdle() {
        Instant cutoff = Instant.now().minus(IDLE);
        byConversation.entrySet().removeIf(e -> {
            ShellSession s = e.getValue();
            if (!s.busy() && s.lastUsed().isBefore(cutoff)) { s.close(); return true; }
            return false;
        });
    }
}
