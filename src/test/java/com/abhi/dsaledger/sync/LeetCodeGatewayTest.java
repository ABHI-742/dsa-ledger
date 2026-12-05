package com.abhi.dsaledger.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;

import com.abhi.dsaledger.sync.LeetCodeClient.LeetCodeException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class LeetCodeGatewayTest {

    private final LeetCodeClient client = mock(LeetCodeClient.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private LeetCodeGateway gateway() {
        CircuitBreakerConfig breaker = CircuitBreakerConfig.from(LeetCodeGateway.defaultBreaker())
            .slidingWindowSize(4).minimumNumberOfCalls(4).waitDurationInOpenState(Duration.ofMinutes(1)).build();
        RateLimiterConfig limiter = RateLimiterConfig.custom().limitForPeriod(1000)
            .limitRefreshPeriod(Duration.ofSeconds(1)).timeoutDuration(Duration.ZERO).build();
        return new LeetCodeGateway(client, meters, breaker, limiter);
    }

    @Test
    void opensAfterRepeatedOutagesAndThenFailsFastWithoutCallingLeetCode() {
        when(client.recentAccepted(anyString(), anyInt()))
            .thenThrow(new LeetCodeException("LeetCode request failed: 503", true));
        LeetCodeGateway gw = gateway();
        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> gw.recentAccepted("u", 20)).hasMessageContaining("503");
        }
        assertThat(gw.state()).isEqualTo(CircuitBreaker.State.OPEN);

        assertThatThrownBy(() -> gw.recentAccepted("u", 20))
            .isInstanceOfSatisfying(LeetCodeException.class, e -> assertThat(e.retryable()).isTrue())
            .hasMessageContaining("circuit breaker is open");
        verify(client, times(4)).recentAccepted(anyString(), anyInt());
        assertThat(meters.find("resilience4j.circuitbreaker.state").tag("name", "leetcode").gauges()).isNotEmpty();
    }

    @Test
    void unknownUsersDoNotCountAsLeetCodeFailures() {
        when(client.recentAccepted(anyString(), anyInt()))
            .thenThrow(new LeetCodeException("LeetCode: That user does not exist.", false));
        LeetCodeGateway gw = gateway();
        for (int i = 0; i < 10; i++) {
            assertThatThrownBy(() -> gw.recentAccepted("ghost", 20)).hasMessageContaining("does not exist");
        }
        assertThat(gw.state()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void passesResultsThroughWhenHealthy() {
        when(client.recentAccepted("ok", 20)).thenReturn(List.of());
        assertThat(gateway().recentAccepted("ok", 20)).isEmpty();
    }
}
