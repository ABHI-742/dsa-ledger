package com.abhi.dsaledger.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;

class BackoffTest {

    private final Duration base = Duration.ofSeconds(5);
    private final Duration max = Duration.ofMinutes(10);

    @Test
    void doublesEachAttemptWithinTheUpperHalfOfTheWindow() {
        Backoff low = new Backoff(base, max, () -> 0.0);
        Backoff high = new Backoff(base, max, () -> 0.999_999);
        // attempt n: window base * 2^(n-1); delay in [window/2, window)
        assertThat(low.delay(1)).isEqualTo(Duration.ofMillis(2500));
        assertThat(high.delay(1)).isBetween(Duration.ofMillis(4999), Duration.ofMillis(5000));
        assertThat(low.delay(2)).isEqualTo(Duration.ofSeconds(5));
        assertThat(low.delay(4)).isEqualTo(Duration.ofSeconds(20));
    }

    @Test
    void isCappedAndDoesNotOverflowForHugeAttemptCounts() {
        Backoff low = new Backoff(base, max, () -> 0.0);
        Backoff high = new Backoff(base, max, () -> 0.999_999);
        assertThat(low.delay(20)).isEqualTo(Duration.ofMinutes(5));
        assertThat(high.delay(1_000)).isLessThanOrEqualTo(max);
        assertThat(low.delay(1_000)).isEqualTo(Duration.ofMinutes(5));
    }
}
