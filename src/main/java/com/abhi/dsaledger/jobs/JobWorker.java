package com.abhi.dsaledger.jobs;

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
import org.springframework.stereotype.Component;

/**
 * Polls the job table and runs jobs on virtual threads, at most {@code concurrency} at a time per
 * instance. Every instance runs one; SKIP LOCKED in {@link JobQueue#claim} keeps them from colliding.
 *
 * <p>Outcome of a run: success, DONE. {@link Job.PermanentFailure} or last attempt used, DEAD (and
 * the handler's onDead). Any other exception, back to QUEUED after an exponential backoff with jitter.
 * On shutdown it stops claiming and waits briefly for running jobs; anything still running is picked up
 * by another instance when its lease expires.
 */
@Component
public class JobWorker implements DisposableBean {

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

    public JobWorker(JobQueue queue, List<JobHandler> handlers, MeterRegistry meters, DsaLedgerProperties props) {
        this.queue = queue;
        this.handlers = handlers.stream().collect(Collectors.toMap(JobHandler::type, Function.identity()));
        this.meters = meters;
        this.config = props.jobs();
        this.backoff = new Backoff(config.backoffBase(), config.backoffMax(), () -> ThreadLocalRandom.current().nextDouble());
        this.slots = new Semaphore(config.concurrency());
        this.workerId = ManagementFactory.getRuntimeMXBean().getName() + "/" + UUID.randomUUID().toString().substring(0, 8);
        for (String status : List.of("QUEUED", "RUNNING", "DEAD")) {
            Gauge.builder("dsaledger.jobs", queue, q -> q.countsByStatus().getOrDefault(status, 0L))
                .tag("status", status).register(meters);
        }
    }

    /** Called by {@link JobPoller} on a fixed delay: claims as many jobs as there are free slots. */
    public void poll() {
        if (stopping.get()) {
            return;
        }
        reapIfDue();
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

    private void safeOnDead(JobHandler handler, Job job, String error) {
        try {
            handler.onDead(job.payload(), error);
        } catch (RuntimeException e) {
            log.warn("onDead for job {} failed: {}", job.id(), e.getMessage());
        }
    }

    @Override
    public void destroy() throws InterruptedException {
        stopping.set(true);
        executor.shutdown();
        if (!executor.awaitTermination(20, TimeUnit.SECONDS)) {
            log.warn("Jobs still running at shutdown; their leases will expire and another instance will retry them");
        }
    }
}
