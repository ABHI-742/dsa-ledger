package com.abhi.dsaledger.ai;

import java.time.Duration;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.resilience.annotation.ConcurrencyLimit;

/**
 * Wraps the configured LLM with what every call needs, so callers only deal with the answer:
 * <ul>
 *   <li>An Observation {@code dsaledger.llm.chat}: a timer (tags: provider, tools, stop_reason, error) and a
 *       trace span, the parent of the HTTP client span. Prompts and answers are never recorded, since they hold
 *       users' questions.</li>
 *   <li>Token counters {@code dsaledger.llm.tokens} (type: input, output, cache_read) per provider.</li>
 *   <li>A circuit breaker {@code llm}: after repeated failures calls fail at once for a minute instead of each
 *       waiting for the timeout. Callers catch the failure and answer without the model.</li>
 *   <li>A concurrency cap ({@code dsaledger.llm.max-concurrent}, default 16): further calls wait their turn, so a
 *       burst of questions on virtual threads cannot open hundreds of provider connections at once.</li>
 * </ul>
 */
public class ObservedLlmClient implements LlmClient {

    private final LlmClient delegate;
    private final ObservationRegistry observations;
    private final MeterRegistry meters;
    private final CircuitBreaker breaker;

    public ObservedLlmClient(LlmClient delegate, ObservationRegistry observations, MeterRegistry meters) {
        this(delegate, observations, meters, defaultBreaker());
    }

    ObservedLlmClient(LlmClient delegate, ObservationRegistry observations, MeterRegistry meters,
                      CircuitBreakerConfig breakerConfig) {
        this.delegate = delegate;
        this.observations = observations;
        this.meters = meters;
        CircuitBreakerRegistry breakers = CircuitBreakerRegistry.of(breakerConfig);
        this.breaker = breakers.circuitBreaker("llm");
        TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers).bindTo(meters);
    }

    static CircuitBreakerConfig defaultBreaker() {
        return CircuitBreakerConfig.custom()
            .slidingWindowSize(20)
            .minimumNumberOfCalls(5)
            .failureRateThreshold(50)
            .waitDurationInOpenState(Duration.ofSeconds(60))
            .permittedNumberOfCallsInHalfOpenState(2)
            .build();
    }

    @Override
    public boolean enabled() {
        return delegate.enabled();
    }

    @Override
    public String name() {
        return delegate.name();
    }

    @Override
    public boolean supportsTools() {
        return delegate.supportsTools();
    }

    @Override
    @ConcurrencyLimit(limitString = "${dsaledger.llm.max-concurrent:16}")
    public Chat.Reply chat(Chat.Request request) {
        Observation obs = Observation.createNotStarted("dsaledger.llm.chat", observations)
            .contextualName("llm chat")
            .lowCardinalityKeyValue("provider", delegate.name())
            .lowCardinalityKeyValue("tools", String.valueOf(!request.tools().isEmpty()))
            .lowCardinalityKeyValue("stop_reason", "none");
        return obs.observe(() -> {
            Chat.Reply reply = breaker.executeSupplier(() -> delegate.chat(request));
            obs.lowCardinalityKeyValue("stop_reason", reply.stopReason());
            count("input", reply.usage().input());
            count("output", reply.usage().output());
            count("cache_read", reply.usage().cacheRead());
            LlmCallScope.record(delegate.name(), reply.usage());
            return reply;
        });
    }

    private void count(String type, int tokens) {
        if (tokens > 0) {
            meters.counter("dsaledger.llm.tokens", "provider", delegate.name(), "type", type).increment(tokens);
        }
    }

    CircuitBreaker breaker() {
        return breaker;
    }
}
