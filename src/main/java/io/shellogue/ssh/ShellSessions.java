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
    private final org.springframework.beans.factory.ObjectProvider<SandboxEnsurer> sandboxes;
    private final TerminalLimits limits;

    ShellSessions(ConversationRepository conversations, HostRepository hosts, HostAccessRepository access,
                  AppUserRepository users, SshConnector connector,
                  org.springframework.beans.factory.ObjectProvider<SandboxEnsurer> sandboxes, TerminalLimits limits) {
        this.sandboxes = sandboxes;
        this.limits = limits;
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
        if (user.demo() && !host.isDemo()) {
            closeFor(user.id(), c.hostId(), c.account());
            throw new SshFailure(SshFailure.Kind.NO_ACCESS, "Demo users can only use demo sandboxes.");
        }
        // A sandbox may have been reaped since the last visit: bring it back before opening a shell on it.
        if (host.isDemo() && !byConversation.containsKey(c.id())) {
            SandboxEnsurer ensurer = sandboxes.getIfAvailable();
            if (ensurer == null) throw new SshFailure(SshFailure.Kind.UNREACHABLE, "Demo sandboxes are not enabled.");
            ensurer.ensure(host, user.id());
        }
        return byConversation.computeIfAbsent(c.id(), k -> new ShellSession(host, c.account(), user.id(), connector));
    }

    /** The latest moment anybody used a shell on this host, or now if one is mid-command; empty if none is open. */
    public java.util.Optional<Instant> lastActivity(UUID hostId) {
        Instant latest = null;
        for (ShellSession s : byConversation.values()) {
            if (!s.host().id().equals(hostId)) continue;
            if (s.busy()) return java.util.Optional.of(Instant.now());
            if (latest == null || s.lastUsed().isAfter(latest)) latest = s.lastUsed();
        }
        return java.util.Optional.ofNullable(latest);
    }

    /** How many terminals this user has open now, across all their conversations. */
    public long terminalsOpen(UUID userId) {
        return byConversation.values().stream().filter(s -> s.userId().equals(userId)).mapToLong(ShellSession::terminalCount).sum();
    }

    /** The live session for a conversation if there is one; never creates one, and never touches a host. */
    public java.util.Optional<ShellSession> existing(UUID conversationId) {
        return java.util.Optional.ofNullable(byConversation.get(conversationId));
    }

    /** Whether this user is a self-service demo account, which gets smaller limits. */
    public boolean isDemoUser(UUID userId) { return users.findById(userId).map(AppUser::demo).orElse(false); }

    public TerminalLimits limits() { return limits; }

    /**
     * Closes one terminal of the user's own conversation. It checks only that the conversation is theirs: ending a
     * terminal needs no access to the host, and it never opens a connection (or a demo sandbox) to do it.
     */
    public boolean closeTerminal(String username, UUID conversationId, String terminalId) {
        AppUser u = users.findByUsernameIgnoreCase(username).filter(AppUser::enabled).orElse(null);
        if (u == null) return false;
        if (conversations.findById(conversationId).filter(x -> x.userId().equals(u.id())).isEmpty()) return false;
        ShellSession s = byConversation.get(conversationId);
        return s != null && s.closeTerminal(terminalId);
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
        // A terminal nobody has looked at for a while goes too, so a closed browser tab does not leave programs running.
        Instant unattended = Instant.now().minus(limits.detachedFor());
        byConversation.values().forEach(s -> s.closeTerminalsDetachedBefore(unattended));
    }
}
