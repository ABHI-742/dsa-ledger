package com.abhi.dsaledger.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.resilience.annotation.EnableResilientMethods;

/** The {@code @ConcurrencyLimit} on the LLM client holds when it runs as a Spring bean, as it does in the app. */
class ObservedLlmClientConcurrencyTest {

    /** A model that takes a while to answer and records how many calls overlap. */
    static final class SlowModel implements LlmClient {
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public String name() {
            return "slow";
        }

        @Override
        public Chat.Reply chat(Chat.Request request) {
            peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                inFlight.decrementAndGet();
            }
            return new Chat.Reply("ok", List.of(), "end", Chat.Usage.NONE);
        }
    }

    static final SlowModel MODEL = new SlowModel();

    @Configuration(proxyBeanMethods = false)
    @EnableResilientMethods
    static class Config {
        @Bean
        LlmClient llmClient() {
            return new ObservedLlmClient(MODEL, ObservationRegistry.NOOP, new SimpleMeterRegistry());
        }
    }

    @Test
    void noMoreCallsThanTheLimitReachTheModelAtOnce() throws Exception {
        try (var ctx = new AnnotationConfigApplicationContext()) {
            ctx.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("test", Map.of("dsaledger.llm.max-concurrent", "3")));
            ctx.register(Config.class);
            ctx.refresh();
            LlmClient client = ctx.getBean(LlmClient.class);

            CountDownLatch start = new CountDownLatch(1);
            List<Future<Chat.Reply>> calls = new ArrayList<>();
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 12; i++) {
                    calls.add(pool.submit(() -> {
                        start.await();
                        return client.chat(new Chat.Request("s", List.of(), List.of(), false));
                    }));
                }
                start.countDown();
                for (Future<Chat.Reply> call : calls) {
                    assertThat(call.get(10, TimeUnit.SECONDS).text()).isEqualTo("ok");
                }
            }
            assertThat(MODEL.peak.get()).isBetween(2, 3);
        }
    }
}
