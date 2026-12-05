package com.abhi.dsaledger.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class GcraTest {

    // 6 requests per minute: one every 10 s, bursts of up to 3
    private static final long INTERVAL = 10_000;
    private static final int BURST = 3;

    @Test
    void allowsABurstThenSpacesRequestsAtTheSustainedRate() {
        Long tat = null;
        long now = 1_000_000;
        for (int i = 0; i < BURST; i++) {
            Gcra.Decision d = Gcra.decide(tat, now, INTERVAL, BURST);
            assertThat(d.allowed()).as("burst request %d", i + 1).isTrue();
            tat = d.newTat();
        }
        Gcra.Decision denied = Gcra.decide(tat, now, INTERVAL, BURST);
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterMillis()).isEqualTo(INTERVAL);
        assertThat(denied.newTat()).as("a denied request costs nothing").isEqualTo(tat);

        assertThat(Gcra.decide(tat, now + INTERVAL - 1, INTERVAL, BURST).allowed()).isFalse();
        assertThat(Gcra.decide(tat, now + INTERVAL, INTERVAL, BURST).allowed()).isTrue();
    }

    @Test
    void idleTimeRefillsTheBurstButNoFurther() {
        long now = 0;
        Long tat = null;
        for (int i = 0; i < BURST; i++) {
            tat = Gcra.decide(tat, now, INTERVAL, BURST).newTat();
        }
        long later = now + 10 * 60_000; // ten idle minutes
        for (int i = 0; i < BURST; i++) {
            Gcra.Decision d = Gcra.decide(tat, later, INTERVAL, BURST);
            assertThat(d.allowed()).isTrue();
            tat = d.newTat();
        }
        assertThat(Gcra.decide(tat, later, INTERVAL, BURST).allowed()).as("idle time does not bank extra").isFalse();
    }
}
