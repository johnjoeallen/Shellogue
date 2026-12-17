package io.shellogue.auth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A sliding window of events per key, held in memory. A key is "blocked" once it has {@code max} events inside the
 * window, and unblocks as the oldest ones age out. State is lost on restart (acceptable for a single instance) and
 * the number of keys is capped so a flood of distinct names cannot exhaust memory.
 */
public final class RateLimiter {

    private final int max;
    private final Duration window;
    private final int maxKeys;
    private final Clock clock;
    private final Map<String, Deque<Instant>> hits = new LinkedHashMap<>();

    public RateLimiter(int max, Duration window) { this(max, window, 50_000, Clock.systemUTC()); }

    public RateLimiter(int max, Duration window, int maxKeys, Clock clock) {
        this.max = max;
        this.window = window;
        this.maxKeys = maxKeys;
        this.clock = clock;
    }

    /** Counts one event. Returns the number now inside the window. */
    public synchronized int record(String key) {
        Deque<Instant> q = hits.remove(key); // re-inserted below, so the map stays ordered by recent use
        if (q == null) q = new ArrayDeque<>();
        prune(q);
        q.addLast(clock.instant());
        hits.put(key, q);
        while (hits.size() > maxKeys) {
            Iterator<String> it = hits.keySet().iterator();
            it.next();
            it.remove();
        }
        return q.size();
    }

    public synchronized boolean blocked(String key) {
        Deque<Instant> q = hits.get(key);
        if (q == null) return false;
        prune(q);
        if (q.isEmpty()) { hits.remove(key); return false; }
        return q.size() >= max;
    }

    /** Counts the event only if the key is not already blocked. Returns false when it is blocked. */
    public synchronized boolean tryAcquire(String key) {
        if (blocked(key)) return false;
        record(key);
        return true;
    }

    public synchronized void clear(String key) { hits.remove(key); }

    private void prune(Deque<Instant> q) {
        Instant cutoff = clock.instant().minus(window);
        while (!q.isEmpty() && q.peekFirst().isBefore(cutoff)) q.removeFirst();
    }
}
