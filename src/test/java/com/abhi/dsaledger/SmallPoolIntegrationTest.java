package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

/**
 * With two pooled connections, many requests that write an audit record inside their transaction must not starve
 * the pool: the record joins the caller's transaction instead of waiting for a second connection.
 */
@TestPropertySource(properties = {"spring.datasource.hikari.maximum-pool-size=2",
    "spring.datasource.hikari.connection-timeout=5000"})
class SmallPoolIntegrationTest extends IntegrationTestBase {

    @Test
    void twentyConcurrentSignUpsAllSucceedOnTwoConnections() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(20);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        try {
            for (int i = 0; i < 20; i++) {
                String name = "pool" + i + "-" + UUID.randomUUID().toString().substring(0, 8);
                results.add(pool.submit(() -> {
                    go.await();
                    return mvc.perform(jsonBody(post("/api/auth/register"),
                        Map.of("username", name, "password", "quiet-river-stone-42")))
                        .andReturn().getResponse().getStatus();
                }));
            }
            long start = System.nanoTime();
            go.countDown();
            for (Future<Integer> r : results) {
                assertThat(r.get()).isEqualTo(201);
            }
            assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(20_000);
        } finally {
            pool.shutdownNow();
        }
    }
}
