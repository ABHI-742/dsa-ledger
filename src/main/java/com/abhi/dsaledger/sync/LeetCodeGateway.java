package com.abhi.dsaledger.sync;

import java.time.Duration;
import java.util.List;

import com.abhi.dsaledger.sync.LeetCodeClient.AcceptedSubmission;
import com.abhi.dsaledger.sync.LeetCodeClient.LeetCodeException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedRateLimiterMetrics;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import io.github.resilience4j.ratelimiter.RateLimiterRegistry;
import io.github.resilience4j.ratelimiter.RequestNotPermitted;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Every call to LeetCode goes through here: a client-side rate limit (be a polite consumer of a public API,
 * and stay under its throttling) and a circuit breaker. When most recent calls fail for retryable reasons,
 * the breaker opens and calls fail fast for a while instead of piling up timeouts in every job worker;
 * the jobs go back to the queue with backoff and retry after the breaker closes again.
 * "User does not exist" answers are not failures of LeetCode and never open the breaker.
 */
@Component
public class LeetCodeGateway {

    private final LeetCodeClient client;
    private final CircuitBreaker breaker;
    private final RateLimiter limiter;

    @Autowired
    public LeetCodeGateway(LeetCodeClient client, MeterRegistry meters) {
        this(client, meters, defaultBreaker(), defaultLimiter());
    }

    LeetCodeGateway(LeetCodeClient client, MeterRegistry meters, CircuitBreakerConfig breakerConfig,
                    RateLimiterConfig limiterConfig) {
        this.client = client;
        CircuitBreakerRegistry breakers = CircuitBreakerRegistry.of(breakerConfig);
        RateLimiterRegistry limiters = RateLimiterRegistry.of(limiterConfig);
        this.breaker = breakers.circuitBreaker("leetcode");
        this.limiter = limiters.rateLimiter("leetcode");
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers).bindTo(meters);
        TaggedRateLimiterMetrics.ofRateLimiterRegistry(limiters).bindTo(meters);
    }

    static CircuitBreakerConfig defaultBreaker() {
        return CircuitBreakerConfig.custom()
            .slidingWindowSize(20)
            .minimumNumberOfCalls(5)
            .failureRateThreshold(50)
            .waitDurationInOpenState(Duration.ofSeconds(60))
            .permittedNumberOfCallsInHalfOpenState(2)
            .recordException(LeetCodeGateway::countsAsFailure)
            .build();
    }

    static RateLimiterConfig defaultLimiter() {
        return RateLimiterConfig.custom()
            .limitForPeriod(2)
            .limitRefreshPeriod(Duration.ofSeconds(1))
            .timeoutDuration(Duration.ofSeconds(10))
            .build();
    }

    static boolean countsAsFailure(Throwable t) {
        return !(t instanceof LeetCodeException e) || e.retryable();
    }

    public List<AcceptedSubmission> recentAccepted(String username, int limit) {
        try {
            // Limiter outside the breaker: waiting for a permit is not a LeetCode failure.
            return RateLimiter.decorateSupplier(limiter,
                CircuitBreaker.decorateSupplier(breaker, () -> client.recentAccepted(username, limit))).get();
        } catch (CallNotPermittedException e) {
            throw new LeetCodeException("LeetCode circuit breaker is open; retrying later", true);
        } catch (RequestNotPermitted e) {
            throw new LeetCodeException("LeetCode client-side rate limit reached; retrying later", true);
        }
    }

    public java.util.Optional<String> aboutMe(String username) {
        try {
            return RateLimiter.decorateSupplier(limiter,
                CircuitBreaker.decorateSupplier(breaker, () -> client.aboutMe(username))).get();
        } catch (CallNotPermittedException e) {
            throw new LeetCodeException("LeetCode circuit breaker is open; retrying later", true);
        } catch (RequestNotPermitted e) {
            throw new LeetCodeException("LeetCode client-side rate limit reached; retrying later", true);
        }
    }

    public CircuitBreaker.State state() {
        return breaker.getState();
    }
}
