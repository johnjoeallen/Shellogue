package io.shellogue.ssh;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.apache.sshd.client.channel.ChannelShell;
import org.apache.sshd.client.session.ClientSession;

/**
 * One interactive terminal: a login shell on a pseudo-terminal, on its own SSH connection. It is separate from the
 * conversation's shell on purpose. The conversational shell has no terminal and wraps every command in markers, so it
 * cannot host full-screen programs; and a separate connection means stopping a command there never kills a program here.
 * What carries over is the working directory, not the environment, aliases or functions.
 *
 * <p>A terminal outlives the browser connection that shows it. A page attaches to see its output (first the recent
 * scrollback, then live) and detaches when it goes away; the program keeps running until the terminal is closed, the
 * conversation is blocked or revoked, the session idles out, or it has been unattended too long. Only one page is
 * attached at a time: attaching again replaces the first.
 *
 * <p>Bytes are passed through untouched in both directions. Input and screen contents are never logged or stored; the
 * scrollback is a small in-memory buffer that ends with the terminal.
 */
public final class TerminalSession {

    /** Receives the terminal's output and its end. Called from SSH I/O threads. */
    public interface Listener {
        void output(byte[] data);
        /** The terminal ended. {@code exited} is true when its shell exited on its own (a program that ran to the end and quit). */
        void closed(String reason, boolean exited);
        /** Another page attached to this terminal; this one no longer receives anything. */
        void detached(String reason);
    }

    public static final int MAX_INPUT_BYTES = 64 * 1024;
    static final int SCROLLBACK_BYTES = 64 * 1024;
    private static final int CHUNK = 16 * 1024;

    private final String id;
    private final int number;
    private final Instant openedAt = Instant.now();
    private final ClientSession session;
    private final ChannelShell channel;
    private final Scrollback scrollback = new Scrollback(SCROLLBACK_BYTES);
    private final Consumer<String> onEnd;
    private final Object lock = new Object(); // guards attached, detachedSince and the order of output
    private Listener attached;
    private Instant detachedSince = Instant.now();
    private volatile OutputStream stdin; // available only once the channel is open
    private volatile boolean closed;
    private volatile String name; // what the user called this tab, or null

    private TerminalSession(String id, int number, ClientSession session, ChannelShell channel, Consumer<String> onEnd) {
        this.id = id;
        this.number = number;
        this.session = session;
        this.channel = channel;
        this.onEnd = onEnd;
    }

    static int clamp(int v, int min, int max) { return Math.max(min, Math.min(max, v)); }

    /**
     * Opens a terminal on an authenticated session. The session is closed with the terminal, or if opening fails.
     * {@code onEnd} is told, once, why it ended; it is how the owner forgets the terminal and records the close.
     */
    static TerminalSession open(String id, int number, ClientSession session, int cols, int rows, String cwd, Consumer<String> onEnd) throws IOException {
        ChannelShell ch = session.createShellChannel();
        try {
            ch.setupSensibleDefaultPty();
            ch.setUsePty(true);
            ch.setPtyType("xterm-256color");
            ch.setPtyColumns(clamp(cols, 10, 500));
            ch.setPtyLines(clamp(rows, 2, 200));
            TerminalSession t = new TerminalSession(id, number, session, ch, onEnd);
            ch.setOut(t.new Sink());
            ch.setErr(t.new Sink());
            ch.open().verify(10, TimeUnit.SECONDS);
            t.stdin = ch.getInvertedIn();
            ch.addCloseFutureListener(f -> t.end("The shell exited.", true));
            if (cwd != null && !cwd.isBlank()) {
                // Start where the conversation is. Quoted so the directory name is only ever a word.
                t.write(("cd -- '" + cwd.replace("'", "'\\''") + "' 2>/dev/null && clear\n").getBytes(StandardCharsets.UTF_8));
            }
            return t;
        } catch (IOException | RuntimeException e) {
            try { ch.close(true); } catch (RuntimeException ignored) { }
            try { session.close(true); } catch (RuntimeException ignored) { }
            throw e;
        }
    }

    public String id() { return id; }

    /** 1, 2, 3 ... in the order the conversation opened its terminals; never reused, so a tab's name stays put. */
    public int number() { return number; }

    public Instant openedAt() { return openedAt; }

    /** What the user called this terminal's tab, or null. */
    public String name() { return name; }

    /** Plain text, one line; anything else is refused. A blank name clears it. */
    public void rename(String newName) {
        String n = newName == null ? "" : newName.strip();
        if (n.length() > Workspace.MAX_NAME) throw new IllegalArgumentException("A name can be at most " + Workspace.MAX_NAME + " characters.");
        if (n.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("A name is one line of plain text.");
        this.name = n.isEmpty() ? null : n;
    }

    public boolean isOpen() { return !closed && channel.isOpen(); }

    /**
     * Shows this terminal to a page: the recent scrollback first, then everything from now on, with nothing missed or
     * repeated in between. A page already attached is told it has been replaced.
     */
    public void attach(Listener listener) {
        Listener replaced;
        synchronized (lock) {
            if (closed) { listener.closed("The terminal has ended.", false); return; }
            replaced = attached;
            attached = listener;
            detachedSince = null;
            byte[] replay = scrollback.snapshot();
            for (int i = 0; i < replay.length; i += CHUNK) listener.output(Arrays.copyOfRange(replay, i, Math.min(replay.length, i + CHUNK)));
        }
        if (replaced != null && replaced != listener) replaced.detached("This terminal was opened in another window.");
    }

    /** The page went away. The terminal keeps running, unattended, until it is reattached or times out. */
    public void detach(Listener listener) {
        synchronized (lock) {
            if (attached != listener) return; // already replaced by a newer page
            attached = null;
            detachedSince = Instant.now();
        }
    }

    /** Since when nobody has been looking at it, or null while a page is attached. */
    public Instant detachedSince() { synchronized (lock) { return detachedSince; } }

    public void write(byte[] data) throws IOException {
        if (closed) throw new IOException("closed");
        if (data.length > MAX_INPUT_BYTES) throw new IllegalArgumentException("Too much input at once.");
        stdin.write(data);
        stdin.flush();
    }

    public void resize(int cols, int rows) throws IOException {
        if (!closed) channel.sendWindowChange(clamp(cols, 10, 500), clamp(rows, 2, 200));
    }

    /**
     * Makes a full-screen program redraw. A window-size change only signals the program if the size really changes, so
     * the terminal is made one row shorter and then put back.
     */
    public void nudge(int cols, int rows) throws IOException {
        int r = clamp(rows, 2, 200);
        resize(cols, Math.max(2, r - 1));
        resize(cols, r);
    }

    public void close() { end("The terminal was closed.", false); }

    private void end(String reason, boolean exited) {
        Listener l;
        synchronized (lock) {
            if (closed) return;
            closed = true;
            l = attached;
            attached = null;
        }
        try { channel.close(true); } catch (RuntimeException ignored) { }
        try { session.close(true); } catch (RuntimeException ignored) { }
        try { onEnd.accept(reason); } catch (RuntimeException ignored) { } // recorded before the page is told
        if (l != null) l.closed(reason, exited);
    }

    private final class Sink extends OutputStream {
        @Override public void write(int b) { write(new byte[] { (byte) b }, 0, 1); }

        @Override public void write(byte[] buf, int off, int len) {
            for (int i = 0; i < len; i += CHUNK) {
                byte[] part = Arrays.copyOfRange(buf, off + i, off + Math.min(len, i + CHUNK));
                synchronized (lock) {
                    if (closed) return;
                    scrollback.append(part);
                    if (attached != null) attached.output(part);
                }
            }
        }
    }
}
