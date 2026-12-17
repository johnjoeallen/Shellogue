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

/**
 * The live shells, one per conversation (chat), and the workspaces: one per user, host and account, holding that user's
 * terminals there. Every lookup re-checks that the user may still use the host, and losing access closes both.
 */
@Component
public class ShellSessions {

    static final Duration IDLE = Duration.ofMinutes(30);

    private final Map<UUID, ShellSession> byConversation = new ConcurrentHashMap<>();
    private record WorkspaceKey(UUID userId, UUID hostId, String account) { }
    private final Map<WorkspaceKey, Workspace> workspaces = new ConcurrentHashMap<>();
    private final ConversationRepository conversations;
    private final HostRepository hosts;
    private final HostAccessRepository access;
    private final AppUserRepository users;
    private final SshConnector connector;
    private final org.springframework.beans.factory.ObjectProvider<SandboxEnsurer> sandboxes;
    private final WorkspaceLimits limits;

    ShellSessions(ConversationRepository conversations, HostRepository hosts, HostAccessRepository access,
                  AppUserRepository users, SshConnector connector,
                  org.springframework.beans.factory.ObjectProvider<SandboxEnsurer> sandboxes, WorkspaceLimits limits) {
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
        for (Workspace w : workspaces.values()) { // somebody typing in a terminal counts too
            if (!w.host().id().equals(hostId) || w.terminalCount() == 0) continue;
            if (latest == null || w.lastUsed().isAfter(latest)) latest = w.lastUsed();
        }
        return java.util.Optional.ofNullable(latest);
    }

    /** How many terminals this user has open now, across all their host accounts. */
    public long terminalsOpen(UUID userId) {
        return workspaces.values().stream().filter(w -> w.userId().equals(userId)).mapToLong(Workspace::terminalCount).sum();
    }

    /** The workspace for the host account this chat is on, created on first use. Never opens a connection. */
    public Workspace workspace(ShellSession chat) {
        return workspaces.computeIfAbsent(new WorkspaceKey(chat.userId(), chat.host().id(), chat.account()),
                k -> new Workspace(chat.host(), chat.account(), chat.userId(), connector));
    }

    /** The workspace for a conversation's host account if it has one; never creates one and never touches a host. */
    public java.util.Optional<Workspace> workspaceOf(Conversation c) {
        return java.util.Optional.ofNullable(workspaces.get(new WorkspaceKey(c.userId(), c.hostId(), c.account())));
    }

    /** Whether this user is a self-service demo account, which gets smaller limits. */
    public boolean isDemoUser(UUID userId) { return users.findById(userId).map(AppUser::demo).orElse(false); }

    public WorkspaceLimits limits() { return limits; }

    /** The user's own conversation, or null. Looks nothing up on any host. */
    private Conversation owned(String username, UUID conversationId) {
        AppUser u = users.findByUsernameIgnoreCase(username).filter(AppUser::enabled).orElse(null);
        if (u == null) return null;
        return conversations.findById(conversationId).filter(x -> x.userId().equals(u.id())).orElse(null);
    }

    /**
     * Closes one terminal on the host account of the user's own conversation. It checks only that the conversation is
     * theirs: ending a terminal needs no access to the host, and it never opens a connection (or a demo sandbox) to do it.
     */
    public boolean closeTerminal(String username, UUID conversationId, String terminalId) {
        Conversation c = owned(username, conversationId);
        return c != null && workspaceOf(c).map(w -> w.closeTerminal(terminalId)).orElse(false);
    }

    /** Names a terminal. Same checks as closing one. */
    public boolean renameTerminal(String username, UUID conversationId, String terminalId, String name) {
        Conversation c = owned(username, conversationId);
        return c != null && workspaceOf(c).map(w -> w.renameTerminal(terminalId, name)).orElse(false);
    }

    /** Ends a chat's shell. Its host account's terminals are not touched. */
    public void closeConversation(UUID conversationId) {
        ShellSession s = byConversation.remove(conversationId);
        if (s != null) s.close();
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
        Workspace w = workspaces.remove(new WorkspaceKey(userId, hostId, account));
        if (w != null) w.closeTerminals();
    }

    public void closeAccount(UUID hostId, String account) {
        byConversation.entrySet().removeIf(e -> {
            ShellSession s = e.getValue();
            if (s.host().id().equals(hostId) && s.account().equals(account)) { s.close(); return true; }
            return false;
        });
        workspaces.entrySet().removeIf(e -> {
            if (e.getKey().hostId().equals(hostId) && e.getKey().account().equals(account)) { e.getValue().closeTerminals(); return true; }
            return false;
        });
    }

    public void closeAllFor(UUID hostId) {
        byConversation.entrySet().removeIf(e -> {
            if (e.getValue().host().id().equals(hostId)) { e.getValue().close(); return true; }
            return false;
        });
        workspaces.entrySet().removeIf(e -> {
            if (e.getKey().hostId().equals(hostId)) { e.getValue().closeTerminals(); return true; }
            return false;
        });
    }

    @PreDestroy
    public void closeAll() {
        byConversation.values().forEach(ShellSession::close);
        byConversation.clear();
        workspaces.values().forEach(Workspace::closeTerminals);
        workspaces.clear();
    }

    @Scheduled(fixedDelay = 60_000)
    void reapIdle() {
        Instant cutoff = Instant.now().minus(IDLE);
        byConversation.entrySet().removeIf(e -> {
            ShellSession s = e.getValue();
            if (!s.busy() && s.lastUsed().isBefore(cutoff)) { s.close(); return true; }
            return false;
        });
        // Terminals nobody has typed in for as long go with the session rule, and one nobody has looked at for a while
        // goes too, so a closed browser tab does not leave programs running.
        Instant unattended = Instant.now().minus(limits.detachedFor());
        workspaces.entrySet().removeIf(e -> {
            Workspace w = e.getValue();
            if (w.terminalCount() > 0 && w.lastUsed().isBefore(cutoff)) w.closeTerminals();
            else w.closeTerminalsDetachedBefore(unattended);
            return w.terminalCount() == 0 && w.lastUsed().isBefore(cutoff);
        });
    }
}
