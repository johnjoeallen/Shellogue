package io.shellogue.ssh;

import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Who is waiting for a free sandbox, first come first served. Only the person at the front is let through when a
 * machine frees up. Waiting people keep their place by asking again every few seconds; anyone who stops asking (closed
 * the tab) drops out after {@link #STALE}, so an abandoned place never holds up everyone behind it.
 */
final class DemoQueue {

    static final Duration STALE = Duration.ofSeconds(30);

    private final Map<UUID, Instant> waiting = new LinkedHashMap<>();

    /** Joins at the back, or (if already waiting) keeps its place. Returns the 1-based position. */
    synchronized int touch(UUID user, Instant now) {
        purge(now);
        waiting.put(user, now); // replacing the value keeps the original position
        int position = 1;
        for (UUID id : waiting.keySet()) {
            if (id.equals(user)) return position;
            position++;
        }
        return position;
    }

    synchronized boolean contains(UUID user, Instant now) {
        purge(now);
        return waiting.containsKey(user);
    }

    /** 1 for the person at the front; 0 if not waiting. */
    synchronized int position(UUID user, Instant now) {
        purge(now);
        int position = 1;
        for (UUID id : waiting.keySet()) {
            if (id.equals(user)) return position;
            position++;
        }
        return 0;
    }

    synchronized boolean isEmpty(Instant now) {
        purge(now);
        return waiting.isEmpty();
    }

    synchronized int size(Instant now) {
        purge(now);
        return waiting.size();
    }

    synchronized void leave(UUID user) { waiting.remove(user); }

    private void purge(Instant now) {
        Instant cutoff = now.minus(STALE);
        for (Iterator<Instant> it = waiting.values().iterator(); it.hasNext();) {
            if (it.next().isBefore(cutoff)) it.remove();
        }
    }
}
