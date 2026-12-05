package com.abhi.dsaledger.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import com.abhi.dsaledger.IntegrationTestBase;
import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The queue's guarantees, against real PostgreSQL: no double claims, dedupe, leases, retries, dead-lettering. */
class JobQueueIntegrationTest extends IntegrationTestBase {

    @Autowired
    DsaLedgerProperties props;

    /** Fails the first {@code failTimes} attempts of each job; "permanent" fails with PermanentFailure. */
    static class Flaky implements JobHandler {
        final Map<Long, AtomicInteger> calls = new ConcurrentHashMap<>();
        final List<String> dead = Collections.synchronizedList(new ArrayList<>());

        @Override
        public String type() {
            return "test-flaky";
        }

        @Override
        public Object handle(JsonNode payload, Context ctx) {
            int n = calls.computeIfAbsent(ctx.jobId(), k -> new AtomicInteger()).incrementAndGet();
            if (payload.path("permanent").asBoolean()) {
                throw new Job.PermanentFailure("bad input");
            }
            if (n <= payload.path("failTimes").asInt()) {
                throw new IllegalStateException("upstream down (call " + n + ")");
            }
            return Map.of("calls", n);
        }

        @Override
        public void onDead(JsonNode payload, String error) {
            dead.add(error);
        }
    }

    private JobWorker worker(Flaky handler) {
        return new JobWorker(jobQueue, List.of(handler), new SimpleMeterRegistry(), props);
    }

    private Job runUntilFinished(JobWorker worker, long id) throws InterruptedException {
        for (int i = 0; i < 500; i++) {
            worker.runDueNow();
            Job job = jobQueue.find(id).orElseThrow();
            if (job.status().equals("DONE") || job.status().equals("DEAD")) {
                return job;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("job " + id + " did not finish");
    }

    @Test
    void concurrentWorkersNeverClaimTheSameJob() throws Exception {
        Set<Long> mine = new HashSet<>();
        for (int i = 0; i < 60; i++) {
            mine.add(jobQueue.enqueue("test-noop", Map.of("i", i), null, null, 3));
        }
        int workers = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        List<Future<List<Long>>> results = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            String name = "w" + w;
            results.add(pool.submit(() -> {
                start.await();
                List<Long> got = new ArrayList<>();
                List<Job> batch;
                while (!(batch = jobQueue.claim(name, 3, Duration.ofMinutes(1))).isEmpty()) {
                    for (Job j : batch) {
                        got.add(j.id());
                        jobQueue.complete(j.id(), name, null);
                    }
                }
                return got;
            }));
        }
        start.countDown();
        List<Long> all = new ArrayList<>();
        for (Future<List<Long>> f : results) {
            all.addAll(f.get());
        }
        pool.shutdown();

        assertThat(new HashSet<>(all)).hasSameSizeAs(all); // nothing claimed twice
        assertThat(all).containsAll(mine);
        assertThat(results.stream().filter(f -> {
            try {
                return !f.get().isEmpty();
            } catch (Exception e) {
                return false;
            }
        }).count()).as("work was spread over several workers").isGreaterThan(1);
    }

    @Test
    void dedupeKeyAllowsOnePendingJobPerKey() {
        long a = jobQueue.enqueue("test-noop", Map.of(), null, "dedupe-test", 3);
        long b = jobQueue.enqueue("test-noop", Map.of(), null, "dedupe-test", 3);
        assertThat(b).isEqualTo(a);

        Job claimed = jobQueue.claim("w", 100, Duration.ofMinutes(1)).stream()
            .filter(j -> j.id() == a).findFirst().orElseThrow();
        assertThat(jobQueue.enqueue("test-noop", Map.of(), null, "dedupe-test", 3)).as("still RUNNING").isEqualTo(a);
        jobQueue.complete(claimed.id(), "w", null);
        assertThat(jobQueue.enqueue("test-noop", Map.of(), null, "dedupe-test", 3)).as("finished: new job").isNotEqualTo(a);
        jobQueue.claim("w", 100, Duration.ofMinutes(1)).forEach(j -> jobQueue.complete(j.id(), "w", null));
    }

    @Test
    void expiredLeaseIsTakenOverAndTheOldWorkerCannotFinishTheJob() {
        long id = jobQueue.enqueue("test-noop", Map.of(), null, null, 3);
        assertThat(jobQueue.claim("slow", 100, Duration.ZERO)).extracting(Job::id).contains(id);

        assertThat(jobQueue.reapExpiredLeases()).extracting(Job::id).doesNotContain(id); // requeued, not buried
        assertThat(jobQueue.find(id).orElseThrow().status()).isEqualTo("QUEUED");
        assertThat(jobQueue.claim("fresh", 100, Duration.ofMinutes(1))).extracting(Job::id).contains(id);

        assertThat(jobQueue.complete(id, "slow", Map.of("by", "slow"))).isFalse();
        assertThat(jobQueue.complete(id, "fresh", Map.of("by", "fresh"))).isTrue();
        Job done = jobQueue.find(id).orElseThrow();
        assertThat(done.attempts()).isEqualTo(2);
        assertThat(done.result().get("by").asText()).isEqualTo("fresh");
    }

    @Test
    void leaseExpiringOnTheLastAttemptBuriesTheJob() {
        long id = jobQueue.enqueue("test-noop", Map.of(), null, null, 1);
        jobQueue.claim("crashed", 100, Duration.ZERO);
        assertThat(jobQueue.reapExpiredLeases()).extracting(Job::id).contains(id);
        Job dead = jobQueue.find(id).orElseThrow();
        assertThat(dead.status()).isEqualTo("DEAD");
        assertThat(dead.lastError()).contains("lease expired");
    }

    @Test
    void retriesWithBackoffThenSucceeds() throws Exception {
        Flaky flaky = new Flaky();
        long id = jobQueue.enqueue("test-flaky", Map.of("failTimes", 2), null, null, 3);
        Job job = runUntilFinished(worker(flaky), id);
        assertThat(job.status()).isEqualTo("DONE");
        assertThat(job.attempts()).isEqualTo(3);
        assertThat(job.result().get("calls").asInt()).isEqualTo(3);
        assertThat(job.lastError()).isNull();
        assertThat(flaky.dead).isEmpty();
    }

    @Test
    void exhaustedRetriesEndInTheDeadLetterStateAndCanBeRequeued() throws Exception {
        Flaky flaky = new Flaky();
        long id = jobQueue.enqueue("test-flaky", Map.of("failTimes", 99), null, null, 3);
        Job job = runUntilFinished(worker(flaky), id);
        assertThat(job.status()).isEqualTo("DEAD");
        assertThat(job.attempts()).isEqualTo(3);
        assertThat(job.lastError()).isEqualTo("upstream down (call 3)");
        assertThat(flaky.dead).containsExactly("upstream down (call 3)");

        assertThat(jobQueue.requeue(id)).isTrue();
        assertThat(jobQueue.requeue(id)).as("only DEAD jobs").isFalse();
        Job again = jobQueue.find(id).orElseThrow();
        assertThat(again.status()).isEqualTo("QUEUED");
        assertThat(again.attempts()).isZero();
        jobQueue.claim("cleanup", 100, Duration.ofMinutes(1)).forEach(j -> jobQueue.bury(j.id(), "cleanup", "test"));
    }

    @Test
    void permanentFailureSkipsRetries() throws Exception {
        Flaky flaky = new Flaky();
        long id = jobQueue.enqueue("test-flaky", Map.of("permanent", true), null, null, 5);
        Job job = runUntilFinished(worker(flaky), id);
        assertThat(job.status()).isEqualTo("DEAD");
        assertThat(job.attempts()).isEqualTo(1);
        assertThat(flaky.dead).containsExactly("bad input");
    }
}
