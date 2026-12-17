package io.shellogue.ssh;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ChannelShell;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.session.ClientSession;

/**
 * One persistent remote shell for one conversation. Commands run in the same shell, so the working
 * directory, environment, aliases and functions carry over.
 *
 * <p>A command is delivered base64-encoded and run with {@code eval}, wrapped in markers that contain a
 * random per-command nonce. Output between the markers belongs to the command; anything else is ignored.
 * Remote output cannot forge the markers because it cannot know the nonce. The exit status and working
 * directory come from the end marker and are still only as trustworthy as the remote shell.
 */
public class ShellSession {

    /** Receives the events of one command. Called from SSH I/O threads. */
    public interface Listener {
        void output(String text);
        void finished(int exit, String cwd, long millis, String note);
    }

    public static final int MAX_COMMAND_BYTES = 64 * 1024;
    public static final long MAX_OUTPUT_CHARS = 8L * 1024 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Host host;
    private final String account;
    private final UUID userId;
    private final SshConnector connector;

    private ClientSession session;
    private ChannelShell channel;
    private OutputStream stdin;
    private volatile Instant lastUsed = Instant.now();
    private String cwd = "";

    // The running command, guarded by `this`.
    private Run run;

    // The interactive terminal, if one is open, guarded by `this`. Closed with the session, so revoking access ends it.
    private TerminalSession terminal;

    private static final class Run {
        final String nonce = HexFormat.of().formatHex(randomBytes(16));
        final String start = "@@SHL:S:" + nonce + "@@\n";
        final String endPrefix = "\n@@SHL:E:" + nonce + ":";
        final Listener listener;
        final long t0 = System.nanoTime();
        final StringBuilder pending = new StringBuilder();
        boolean started;
        long emitted;
        boolean truncated;

        Run(Listener l) { this.listener = l; }
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    public ShellSession(Host host, String account, UUID userId, SshConnector connector) {
        this.host = host;
        this.account = account;
        this.userId = userId;
        this.connector = connector;
    }

    public Host host() { return host; }
    public String account() { return account; }
    public UUID userId() { return userId; }
    public Instant lastUsed() { return lastUsed; }
    public synchronized boolean attached() { return channel != null && channel.isOpen(); }
    public synchronized boolean busy() { return run != null; }
    public synchronized String cwd() { return cwd; }

    /** Opens the SSH connection and shell if there is none. Returns true if a new shell was started. */
    public synchronized boolean ensureOpen() {
        if (attached()) return false;
        closeQuietly();
        ClientSession s = connector.connect(host, account, userId);
        try {
            ChannelShell ch = s.createShellChannel();
            ch.setUsePty(false);
            Sink sink = new Sink();
            ch.setOut(sink);
            ch.setErr(sink);
            ch.open().verify(10, TimeUnit.SECONDS);
            this.session = s;
            this.channel = ch;
            this.stdin = ch.getInvertedIn();
            ch.addCloseFutureListener(f -> shellClosed(ch));
            // Merge stderr into stdout, allow aliases to expand in a non-interactive shell, then wait for the first command.
            stdin.write("exec 2>&1; shopt -s expand_aliases 2>/dev/null; unset PROMPT_COMMAND; PS1=; PS2=\n".getBytes(StandardCharsets.UTF_8));
            stdin.flush();
            return true;
        } catch (IOException | RuntimeException e) {
            s.close(true);
            throw new SshFailure(SshFailure.Kind.UNREACHABLE, "Could not open a shell on " + host.name() + ".", e);
        }
    }

    /**
     * Opens an interactive terminal for this conversation, replacing any that is open. It is a separate connection and
     * shell, started in this conversation's working directory.
     */
    public synchronized TerminalSession openTerminal(int cols, int rows, TerminalSession.Listener listener) {
        closeTerminal();
        ClientSession s = connector.connect(host, account, userId);
        try {
            terminal = TerminalSession.open(s, cols, rows, cwd, listener);
            lastUsed = Instant.now();
            return terminal;
        } catch (IOException | RuntimeException e) {
            throw new SshFailure(SshFailure.Kind.UNREACHABLE, "Could not open a terminal on " + host.name() + ".", e);
        }
    }

    public synchronized boolean terminalOpen() { return terminal != null && terminal.isOpen(); }

    public synchronized void closeTerminal() {
        TerminalSession t = terminal;
        terminal = null;
        if (t != null) t.close();
    }

    /** What a one-off command printed (output and errors together) and how it ended. */
    public record ExecResult(int exit, String output, boolean truncated, boolean timedOut) { }

    /**
     * Runs one command on this conversation's connection, on a channel of its own. It does not touch the conversation's
     * shell, so it works while a command is running there, and it needs no markers. Used for fixed commands that Shellogue
     * builds itself (the manual viewer); never for text the user typed.
     */
    public ExecResult exec(String command, java.time.Duration timeout, int maxBytes) {
        ClientSession s;
        synchronized (this) {
            ensureOpen();
            s = session;
        }
        if (s == null) throw new SshFailure(SshFailure.Kind.UNREACHABLE, "The connection to " + host.name() + " was lost.");
        touch();
        try (ChannelExec ch = s.createExecChannel(command)) {
            var out = new java.io.ByteArrayOutputStream();
            boolean[] over = { false };
            OutputStream limited = new OutputStream() {
                @Override public void write(int b) { write(new byte[] { (byte) b }, 0, 1); }
                @Override public void write(byte[] buf, int off, int len) {
                    int room = maxBytes - out.size();
                    if (room <= 0) { over[0] = true; return; }
                    if (len > room) { out.write(buf, off, room); over[0] = true; } else out.write(buf, off, len);
                }
            };
            ch.setOut(limited);
            ch.setErr(limited);
            ch.open().verify(timeout);
            var events = ch.waitFor(java.util.EnumSet.of(ClientChannelEvent.CLOSED), timeout);
            boolean timedOut = !events.contains(ClientChannelEvent.CLOSED);
            Integer status = ch.getExitStatus();
            return new ExecResult(status == null ? -1 : status, out.toString(StandardCharsets.UTF_8), over[0], timedOut);
        } catch (IOException e) {
            throw new SshFailure(SshFailure.Kind.UNREACHABLE, "The connection to " + host.name() + " was lost.", e);
        }
    }

    /** Counts as use, so a terminal somebody is typing in is not reaped as idle. */
    public void touch() { lastUsed = Instant.now(); }

    /** Starts a command. The listener is told when it ends, however it ends. */
    public synchronized void execute(String command, Listener listener) {
        if (run != null) throw new IllegalStateException("A command is already running in this conversation.");
        if (command.getBytes(StandardCharsets.UTF_8).length > MAX_COMMAND_BYTES) throw new IllegalArgumentException("The command is too long.");
        ensureOpen();
        lastUsed = Instant.now();
        Run r = new Run(listener);
        run = r;
        String b64 = Base64.getEncoder().encodeToString(command.getBytes(StandardCharsets.UTF_8));
        String line = "printf '" + r.start.replace("\n", "\\n") + "'; "
                + "eval \"$(printf %s '" + b64 + "' | base64 -d)\" </dev/null; __shl=$?; "
                + "printf '\\n@@SHL:E:" + r.nonce + ":%d:%s@@\\n' \"$__shl\" \"$PWD\"\n";
        try {
            stdin.write(line.getBytes(StandardCharsets.UTF_8));
            stdin.flush();
        } catch (IOException e) {
            run = null;
            closeQuietly();
            throw new SshFailure(SshFailure.Kind.UNREACHABLE, "The connection to " + host.name() + " was lost.", e);
        }
    }

    /**
     * Stops a running command. Without a terminal there is no way to interrupt just one process, so the
     * shell is closed and the next command starts a new one: working directory and environment are lost.
     */
    public synchronized void interrupt() {
        Run r = run;
        if (r == null) return;
        closeQuietly();
        finish(r, 130, "Interrupted. The shell was restarted, so its working directory and environment were reset.");
    }

    public synchronized void close() {
        Run r = run;
        closeTerminal();
        closeQuietly();
        if (r != null) finish(r, -1, "The session was closed.");
    }

    private synchronized void shellClosed(ChannelShell ch) {
        if (ch != channel) return;
        Run r = run;
        closeQuietly();
        if (r != null) finish(r, -1, "The shell exited or the connection was lost. Its state is gone; the next command starts a new shell.");
    }

    private void closeQuietly() {
        try { if (channel != null) channel.close(true); } catch (RuntimeException ignored) { }
        try { if (session != null) session.close(true); } catch (RuntimeException ignored) { }
        channel = null;
        session = null;
        stdin = null;
    }

    // ---- output parsing ----

    private final class Sink extends OutputStream {
        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE);
        private ByteBuffer carry = ByteBuffer.allocate(0);

        @Override public void write(int b) { write(new byte[] {(byte) b}, 0, 1); }

        @Override public void write(byte[] buf, int off, int len) {
            ByteBuffer in = ByteBuffer.allocate(carry.remaining() + len);
            in.put(carry).put(buf, off, len).flip();
            CharBuffer out = CharBuffer.allocate(in.remaining() + 1);
            decoder.decode(in, out, false);
            out.flip();
            carry = in.compact().flip(); // an incomplete multi-byte sequence waits for the next chunk
            if (out.hasRemaining()) feed(out.toString());
        }
    }

    private synchronized void feed(String text) {
        Run r = run;
        if (r == null) return; // shell start-up chatter or output after a command: not ours
        r.pending.append(text);
        if (!r.started) {
            int i = r.pending.indexOf(r.start);
            if (i < 0) {
                int keep = r.start.length() - 1;
                if (r.pending.length() > keep) r.pending.delete(0, r.pending.length() - keep);
                return;
            }
            r.pending.delete(0, i + r.start.length());
            r.started = true;
        }
        int e = r.pending.indexOf(r.endPrefix);
        if (e >= 0) {
            int close = r.pending.indexOf("@@\n", e + r.endPrefix.length());
            if (close < 0) { // end marker still arriving
                emit(r, r.pending.substring(0, e));
                r.pending.delete(0, e);
                return;
            }
            emit(r, r.pending.substring(0, e));
            String[] parts = r.pending.substring(e + r.endPrefix.length(), close).split(":", 2);
            int exit = -1;
            String dir = "";
            try {
                exit = Integer.parseInt(parts[0]);
                dir = parts.length > 1 ? parts[1] : "";
            } catch (NumberFormatException ignored) { }
            cwd = dir;
            finish(r, exit, r.truncated ? "Output was truncated at " + (MAX_OUTPUT_CHARS / 1024 / 1024) + " MiB." : null);
            return;
        }
        int hold = r.endPrefix.length() - 1;
        if (r.pending.length() > hold) {
            emit(r, r.pending.substring(0, r.pending.length() - hold));
            r.pending.delete(0, r.pending.length() - hold);
        }
    }

    private void emit(Run r, String text) {
        if (text.isEmpty()) return;
        if (r.emitted >= MAX_OUTPUT_CHARS) { r.truncated = true; return; }
        if (r.emitted + text.length() > MAX_OUTPUT_CHARS) {
            text = text.substring(0, (int) (MAX_OUTPUT_CHARS - r.emitted));
            r.truncated = true;
        }
        r.emitted += text.length();
        r.listener.output(text);
    }

    private void finish(Run r, int exit, String note) {
        if (run == r) run = null;
        lastUsed = Instant.now();
        r.listener.finished(exit, cwd, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - r.t0), note);
    }
}
