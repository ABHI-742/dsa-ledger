package com.abhi.dsaledger.ratelimit;

import org.jspecify.annotations.Nullable;

/**
 * Generic Cell Rate Algorithm: a token bucket stored as one number per key, the "theoretical arrival time"
 * (TAT) of the next request if requests arrived exactly at the sustained rate. A request is allowed when
 * the TAT is no more than {@code burst} intervals ahead of now. One read and one write per check, no
 * background refill, exact Retry-After. The Redis Lua script in {@link RateLimiter} is the same function.
 */
final class Gcra {

    record Decision(boolean allowed, long newTat, long retryAfterMillis) {
    }

    private Gcra() {
    }

    /**
     * @param tat        stored TAT in ms, or null for a key never seen (or expired)
     * @param now        current time in ms
     * @param intervalMs time per request at the sustained rate (period / requests)
     * @param burst      how many requests may arrive back to back
     */
    static Decision decide(@Nullable Long tat, long now, long intervalMs, int burst) {
        long base = tat == null ? now : Math.max(tat, now);
        long newTat = base + intervalMs;
        long allowAt = newTat - intervalMs * burst;
        if (now < allowAt) {
            return new Decision(false, base, allowAt - now);
        }
        return new Decision(true, newTat, 0);
    }
}
