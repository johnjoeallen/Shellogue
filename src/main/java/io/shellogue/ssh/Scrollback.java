package io.shellogue.ssh;

/**
 * The last few KiB of a terminal's output, kept in memory so a page that reconnects (a reload, a dropped connection) can
 * see recent text again. It is never written anywhere, and it goes away with the terminal: terminal output can hold
 * secrets, so it is treated like the screen, not like a log.
 *
 * <p>When older output has been dropped, the first line of a snapshot is skipped, so it never starts in the middle of a
 * UTF-8 character or an escape sequence. Only text is replayed: a full-screen program has to redraw itself (the caller
 * nudges the window size for that).
 */
final class Scrollback {

    private final byte[] ring;
    private int start;      // index of the oldest byte
    private int size;       // bytes held
    private boolean dropped; // true once the oldest output has been thrown away

    Scrollback(int capacity) {
        if (capacity < 16) throw new IllegalArgumentException("capacity too small");
        this.ring = new byte[capacity];
    }

    synchronized void append(byte[] data) {
        int n = data.length;
        if (n >= ring.length) { // only the tail of this chunk fits
            System.arraycopy(data, n - ring.length, ring, 0, ring.length);
            start = 0;
            size = ring.length;
            dropped = true;
            return;
        }
        int overflow = size + n - ring.length;
        if (overflow > 0) { start = (start + overflow) % ring.length; size -= overflow; dropped = true; }
        int end = (start + size) % ring.length;
        int first = Math.min(n, ring.length - end);
        System.arraycopy(data, 0, ring, end, first);
        if (first < n) System.arraycopy(data, first, ring, 0, n - first);
        size += n;
    }

    /** What is held, oldest first, starting at a line boundary if anything was dropped. */
    synchronized byte[] snapshot() {
        byte[] out = new byte[size];
        int first = Math.min(size, ring.length - start);
        System.arraycopy(ring, start, out, 0, first);
        if (first < size) System.arraycopy(ring, 0, out, first, size - first);
        if (!dropped) return out;
        int from = 0;
        while (from < out.length && out[from] != '\n') from++;
        from = from < out.length ? from + 1 : 0; // no newline at all: keep it, trimming only a split UTF-8 character
        if (from == 0) while (from < out.length && (out[from] & 0xC0) == 0x80) from++;
        return java.util.Arrays.copyOfRange(out, from, out.length);
    }

    synchronized int size() { return size; }
}
