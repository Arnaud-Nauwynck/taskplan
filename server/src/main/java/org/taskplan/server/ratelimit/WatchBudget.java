package org.taskplan.server.ratelimit;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Counts the watch streams each principal holds open (PRD.md, Limits: watch streams per principal). A stream takes a slot when
 * it opens and gives it back when it ends, however it ends.
 */
public final class WatchBudget {

    private final int perPrincipal;
    private final Map<String, Integer> open = new ConcurrentHashMap<>();

    /** @param perPrincipal watch streams one principal may hold open at once */
    public WatchBudget(int perPrincipal) {
        if (perPrincipal < 1) {
            throw new IllegalArgumentException("perPrincipal must be positive");
        }
        this.perPrincipal = perPrincipal;
    }

    /** Takes a slot for {@code principal}; false when it already holds {@code perPrincipal} streams. */
    public boolean tryAcquire(String principal) {
        boolean[] granted = {false};
        open.compute(principal, (key, count) -> {
            int current = count == null ? 0 : count;
            if (current >= perPrincipal) {
                return count;
            }
            granted[0] = true;
            return current + 1;
        });
        return granted[0];
    }

    /** Gives back a slot taken by {@link #tryAcquire}. */
    public void release(String principal) {
        open.computeIfPresent(principal, (key, count) -> count <= 1 ? null : count - 1);
    }

    /** Streams {@code principal} holds open. */
    public int openCount(String principal) {
        return open.getOrDefault(principal, 0);
    }
}
