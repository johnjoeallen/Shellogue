package io.shellogue.ssh;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import org.apache.sshd.client.channel.ChannelShell;
import org.apache.sshd.client.session.ClientSession;

/**
 * One interactive terminal: a login shell on a pseudo-terminal, on its own SSH connection. It is separate from the
 * conversation's shell on purpose. The conversational shell has no terminal and wraps every command in markers, so it
 * cannot host full-screen programs; and a separate connection means stopping a command there never kills a program here.
 * What carries over is the working directory, not the environment, aliases or functions.
 *
 * <p>Bytes are passed through untouched in both directions. Nothing is recorded of what is typed or shown.
 */
public final class TerminalSession {

    /** Receives the terminal's output and its end. Called from SSH I/O threads. */
    public interface Listener {
        void output(byte[] data);
        void closed(String reason);
    }

    public static final int MAX_INPUT_BYTES = 64 * 1024;
    private static final int CHUNK = 16 * 1024;

    private final ClientSession session;
    private final ChannelShell channel;
    private volatile OutputStream stdin; // available only once the channel is open
    private final Listener listener;
    private volatile boolean closed;

    private TerminalSession(ClientSession session, ChannelShell channel, Listener listener) {
        this.session = session;
        this.channel = channel;
        this.listener = listener;
    }

    static int clamp(int v, int min, int max) { return Math.max(min, Math.min(max, v)); }

    /** Opens a terminal on an authenticated session. The session is closed with the terminal, or if opening fails. */
    static TerminalSession open(ClientSession session, int cols, int rows, String cwd, Listener listener) throws IOException {
        ChannelShell ch = session.createShellChannel();
        try {
            ch.setupSensibleDefaultPty();
            ch.setUsePty(true);
            ch.setPtyType("xterm-256color");
            ch.setPtyColumns(clamp(cols, 10, 500));
            ch.setPtyLines(clamp(rows, 2, 200));
            TerminalSession t = new TerminalSession(session, ch, listener);
            ch.setOut(t.new Sink());
            ch.setErr(t.new Sink());
            ch.open().verify(10, TimeUnit.SECONDS);
            t.stdin = ch.getInvertedIn();
            ch.addCloseFutureListener(f -> t.end("The shell exited."));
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

    public boolean isOpen() { return !closed && channel.isOpen(); }

    public void write(byte[] data) throws IOException {
        if (closed) throw new IOException("closed");
        if (data.length > MAX_INPUT_BYTES) throw new IllegalArgumentException("Too much input at once.");
        stdin.write(data);
        stdin.flush();
    }

    public void resize(int cols, int rows) throws IOException {
        if (!closed) channel.sendWindowChange(clamp(cols, 10, 500), clamp(rows, 2, 200));
    }

    public void close() { end("The terminal was closed."); }

    private void end(String reason) {
        if (closed) return;
        closed = true;
        try { channel.close(true); } catch (RuntimeException ignored) { }
        try { session.close(true); } catch (RuntimeException ignored) { }
        listener.closed(reason);
    }

    private final class Sink extends OutputStream {
        @Override public void write(int b) { write(new byte[] { (byte) b }, 0, 1); }

        @Override public void write(byte[] buf, int off, int len) {
            for (int i = 0; i < len; i += CHUNK) {
                if (!closed) listener.output(Arrays.copyOfRange(buf, off + i, off + Math.min(len, i + CHUNK)));
            }
        }
    }
}
