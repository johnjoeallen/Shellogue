package io.shellogue.ssh;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.apache.sshd.client.session.ClientSession;

/**
 * Everything of one user's on one host account that is not a chat: their terminals. A chat is a conversation with its
 * own shell; a terminal belongs to the workspace, not to the chat it was opened from, so closing that chat never
 * touches it. A workspace exists only in memory, for as long as it has terminals.
 *
 * <p>Blocking or revoking access closes every terminal here at once (see {@link ShellSessions}).
 */
public final class Workspace {

    /** One terminal as the page lists it. */
    public record TerminalInfo(String id, int number, String name) { }

    static final int TERMINAL_CONNECT_RETRIES = 2;
    static final long TERMINAL_RETRY_PAUSE_MS = 600;
    static final int MAX_NAME = 40;

    private final Host host;
    private final String account;
    private final UUID userId;
    private final SshConnector connector;
    private final Map<String, TerminalSession> terminals = new LinkedHashMap<>(); // guarded by this, in the order opened
    private int terminalSeq;
    private volatile Instant lastUsed = Instant.now();

    Workspace(Host host, String account, UUID userId, SshConnector connector) {
        this.host = host;
        this.account = account;
        this.userId = userId;
        this.connector = connector;
    }

    public UUID userId() { return userId; }

    public Host host() { return host; }

    public String account() { return account; }

    public Instant lastUsed() { return lastUsed; }

    /** Counts as use, so a terminal somebody is typing in is not reaped as idle. */
    public void touch() { lastUsed = Instant.now(); }

    /**
     * Opens another interactive terminal (it never replaces one that is open). It is a separate connection and shell,
     * started in {@code cwd}, normally the working directory of the chat it was opened from. A connection that is refused
     * or does not answer is tried again a couple of times, since a host that is busy with other logins drops some at
     * random. {@code onEnd} hears once, whatever the reason, when this terminal ends.
     */
    public TerminalSession openTerminal(int cols, int rows, String cwd, Consumer<String> onEnd) {
        ClientSession s = connect();
        String id = UUID.randomUUID().toString();
        synchronized (this) {
            int number = ++terminalSeq;
            try {
                TerminalSession t = TerminalSession.open(id, number, s, cols, rows, cwd, reason -> {
                    synchronized (Workspace.this) { terminals.remove(id); }
                    onEnd.accept(reason);
                });
                terminals.put(id, t);
                lastUsed = Instant.now();
                return t;
            } catch (IOException | RuntimeException e) {
                throw new SshFailure(SshFailure.Kind.UNREACHABLE, "Could not open a terminal on " + host.name() + ".", e);
            }
        }
    }

    private ClientSession connect() {
        for (int attempt = 0; ; attempt++) {
            try {
                return connector.connect(host, account, userId);
            } catch (SshFailure e) {
                boolean transientFailure = e.kind() == SshFailure.Kind.UNREACHABLE || e.kind() == SshFailure.Kind.REFUSED;
                if (!transientFailure || attempt >= TERMINAL_CONNECT_RETRIES) throw e;
                try {
                    Thread.sleep(TERMINAL_RETRY_PAUSE_MS * (attempt + 1));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    public synchronized int terminalCount() { return terminals.size(); }

    /** The open terminals, oldest first. */
    public synchronized List<TerminalInfo> terminalInfos() {
        return terminals.values().stream().filter(TerminalSession::isOpen).map(x -> new TerminalInfo(x.id(), x.number(), x.name())).toList();
    }

    /** One of these terminals, or null if there is none with that id (including one that ended). */
    public synchronized TerminalSession terminal(String id) {
        TerminalSession t = id == null ? null : terminals.get(id);
        return t != null && t.isOpen() ? t : null;
    }

    /** Closes one terminal and what runs in it. False if there was none with that id. */
    public boolean closeTerminal(String id) {
        TerminalSession t;
        synchronized (this) { t = terminals.remove(id); }
        if (t == null) return false;
        t.close();
        return true;
    }

    /** Gives a terminal a name for its tab. Plain text, one line, at most {@value #MAX_NAME} characters. */
    public boolean renameTerminal(String id, String name) {
        TerminalSession t = terminal(id);
        if (t == null) return false;
        t.rename(name);
        return true;
    }

    /** Closes every terminal here. */
    public void closeTerminals() {
        List<TerminalSession> all;
        synchronized (this) { all = new ArrayList<>(terminals.values()); terminals.clear(); }
        all.forEach(TerminalSession::close);
    }

    /** Closes terminals nobody has looked at since before {@code cutoff}. Returns how many. */
    public int closeTerminalsDetachedBefore(Instant cutoff) {
        List<TerminalSession> stale;
        synchronized (this) {
            stale = terminals.values().stream().filter(x -> { Instant d = x.detachedSince(); return d != null && d.isBefore(cutoff); }).toList();
        }
        stale.forEach(x -> closeTerminal(x.id()));
        return stale.size();
    }
}
