package com.abhi.dsaledger.jobs;

import org.jspecify.annotations.Nullable;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Polls the job table and runs jobs on virtual threads, at most {@code concurrency} at a time per
 * instance. Every instance runs one; SKIP LOCKED in {@link JobQueue#claim} keeps them from colliding.
 *
 * <p>Outcome of a run: success, DONE. {@link Job.PermanentFailure} or last attempt used, DEAD (and
 * the handler's onDead). Any other exception, back to QUEUED after an exponential backoff with jitter.
 * While a job runs its lease is renewed every third of the lease, so only a dead worker's jobs move elsewhere.
 *
 * <p>Shutdown: the worker is a {@link SmartLifecycle} that stops before the web server begins its graceful drain.
 * It stops claiming, waits up to {@link #SHUTDOWN_WAIT} for running jobs, and returns any still running to the
 * queue (without using up their attempt), so another instance picks them up at once rather than after the lease.
 */
@Component
public class JobWorker implements SmartLifecycle, DisposableBean {

    static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(15);
    private static final Duration GAUGE_REFRESH = Duration.ofSeconds(15);

    private static final Logger log = LoggerFactory.getLogger(JobWorker.class);

    private final JobQueue queue;
    private final Map<String, JobHandler> handlers;
    private final MeterRegistry meters;
    private final DsaLedgerProperties.Jobs config;
    private final Backoff backoff;
    private final Semaphore slots;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final String workerId;
    private volatile long lastReap;
    private volatile long lastHeartbeat;
    private volatile boolean running;
    private final AtomicReference<Map<String, Long>> liveCounts = new AtomicReference<>(Map.of());
    private volatile long countsAt;

    public JobWorker(JobQueue queue, List<JobHandler> handlers, MeterRegistry meters, DsaLedgerProperties props) {
        this.queue = queue;
        this.handlers = handlers.stream().collect(Collectors.toMap(JobHandler::type, Function.identity()));
        this.meters = meters;
        this.config = props.jobs();
        this.backoff = new Backoff(config.backoffBase(), config.backoffMax(), () -> ThreadLocalRandom.current().nextDouble());
        this.slots = new Semaphore(config.concurrency());
        this.workerId = ManagementFactory.getRuntimeMXBean().getName() + "/" + UUID.randomUUID().toString().substring(0, 8);
        // One small query per refresh shared by the three gauges, not a full-table count per gauge per scrape.
        for (String status : List.of("QUEUED", "RUNNING", "DEAD")) {
            Gauge.builder("dsaledger.jobs", this, w -> w.liveCount(status)).tag("status", status).register(meters);
        }
    }

    private double liveCount(String status) {
        long now = System.currentTimeMillis();
        if (now - countsAt > GAUGE_REFRESH.toMillis()) {
            countsAt = now;
            try {
                liveCounts.set(queue.liveCounts());
            } catch (RuntimeException e) {
                log.debug("Could not count jobs: {}", e.getMessage());
            }
        }
        return java.util.Objects.requireNonNull(liveCounts.get()).getOrDefault(status, 0L);
    }

    /** Called by {@link JobPoller} on a fixed delay: claims as many jobs as there are free slots. */
    public void poll() {
        if (stopping.get()) {
            return;
        }
        reapIfDue();
        heartbeatIfDue();
        int free = slots.availablePermits();
        if (free == 0) {
            return;
        }
        List<Job> jobs = queue.claim(workerId, free, config.lease());
        for (Job job : jobs) {
            slots.acquireUninterruptibly();
            executor.execute(() -> {
                try {
                    run(job);
                } finally {
                    slots.release();
                }
            });
        }
    }

    /**
     * Claims and runs due jobs on the calling thread until none are due; returns how many ran. Tests use
     * it (with the poller off) to run exactly the jobs they created, deterministically.
     */
    public int runDueNow() {
        int n = 0;
        List<Job> jobs;
        while (!(jobs = queue.claim(workerId, config.concurrency(), config.lease())).isEmpty()) {
            for (Job job : jobs) {
                run(job);
                n++;
            }
        }
        return n;
    }

    /** Claims and runs job {@code id} on the calling thread if it is due; false if it was not (yet) claimable. */
    public boolean runOne(long id) {
        return queue.claimOne(workerId, id, config.lease()).map(job -> {
            run(job);
            return true;
        }).orElse(false);
    }

    void run(Job job) {
        JobHandler handler = handlers.get(job.type());
        MDC.put("jobId", String.valueOf(job.id()));
        Timer.Sample sample = Timer.start(meters);
        String outcome;
        try {
            if (handler == null) {
                throw new Job.PermanentFailure("no handler for job type " + job.type());
            }
            Object result = handler.handle(job.payload(), new JobHandler.Context(job.id(), job.attempts(), job.maxAttempts()));
            outcome = queue.complete(job.id(), workerId, result) ? "done" : "lost_lease";
        } catch (Exception e) {
            String error = e.getMessage() != null ? e.getMessage() : e.getClass().getName();
            boolean permanent = e instanceof Job.PermanentFailure;
            if (permanent || job.attempts() >= job.maxAttempts()) {
                outcome = queue.bury(job.id(), workerId, error) ? "dead" : "lost_lease";
                if ("dead".equals(outcome) && handler != null) {
                    safeOnDead(handler, job, error);
                }
                log.warn("Job {} ({}) dead after attempt {}/{}: {}", job.id(), job.type(), job.attempts(),
                    job.maxAttempts(), error);
            } else {
                Duration delay = backoff.delay(job.attempts());
                outcome = queue.retryLater(job.id(), workerId, error, delay) ? "retry" : "lost_lease";
                log.info("Job {} ({}) attempt {}/{} failed, retrying in {} ms: {}", job.id(), job.type(),
                    job.attempts(), job.maxAttempts(), delay.toMillis(), error);
            }
        } finally {
            MDC.remove("jobId");
        }
        sample.stop(meters.timer("dsaledger.jobs.run", "type", job.type(), "outcome", outcome));
        if ("lost_lease".equals(outcome)) {
            log.warn("Job {} finished after its lease expired; another worker owns it now", job.id());
        }
    }

    private void reapIfDue() {
        long now = System.currentTimeMillis();
        if (now - lastReap < 30_000) {
            return;
        }
        lastReap = now;
        for (Job dead : queue.reapExpiredLeases()) {
            JobHandler h = handlers.get(dead.type());
            if (h != null) {
                safeOnDead(h, dead, dead.lastError());
            }
        }
    }

    private void heartbeatIfDue() {
        long now = System.currentTimeMillis();
        if (now - lastHeartbeat < config.lease().toMillis() / 3 || slots.availablePermits() == config.concurrency()) {
            return;
        }
        lastHeartbeat = now;
        try {
            queue.extendLeases(workerId, config.lease());
        } catch (RuntimeException e) {
            log.warn("Could not extend job leases: {}", e.getMessage());
        }
    }

    @Override
    public void start() {
        running = true;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Stops first (highest phase): the web server's graceful shutdown runs after this returns. */
    @Override
    public int getPhase() {
        return Integer.MAX_VALUE;
    }

    @Override
    public void stop() {
        if (!running) {
            return;
        }
        running = false;
        stopping.set(true);
        executor.shutdown();
        try {
            if (!executor.awaitTermination(SHUTDOWN_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                int released = queue.release(workerId);
                log.warn("Returned {} unfinished job(s) to the queue at shutdown", released);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            queue.release(workerId);
        } catch (RuntimeException e) {
            log.warn("Could not release jobs at shutdown; their leases will expire: {}", e.getMessage());
        }
    }

    private void safeOnDead(JobHandler handler, Job job, @Nullable String error) {
        try {
            handler.onDead(job.payload(), error);
        } catch (RuntimeException e) {
            log.warn("onDead for job {} failed: {}", job.id(), e.getMessage());
        }
    }

    @Override
    public void destroy() {
        stop(); // when the context is closed without the lifecycle stop (a failed startup, say)
        stopping.set(true);
        executor.shutdownNow();
    }
}
