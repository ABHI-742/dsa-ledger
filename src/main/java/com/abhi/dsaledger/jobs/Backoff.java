package com.abhi.dsaledger.jobs;

import java.time.Duration;
import java.util.function.DoubleSupplier;

/**
 * Exponential backoff with "equal jitter": the delay before retry n is base * 2^(n-1), capped, then a
 * random point in its upper half. The jitter spreads retries out so a burst of jobs that failed together
 * (say, an upstream outage) does not retry in lockstep; keeping half the delay fixed guarantees a minimum wait.
 */
public final class Backoff {

    private final Duration base;
    private final Duration max;
    private final DoubleSupplier random;

    public Backoff(Duration base, Duration max, DoubleSupplier random) {
        this.base = base;
        this.max = max;
        this.random = random;
    }

    /** @param failedAttempt 1 for the first failure */
    public Duration delay(int failedAttempt) {
        double exp = base.toMillis() * Math.pow(2, Math.min(failedAttempt - 1, 30));
        double capped = Math.min(exp, max.toMillis());
        return Duration.ofMillis((long) (capped / 2 + random.getAsDouble() * capped / 2));
    }
}
