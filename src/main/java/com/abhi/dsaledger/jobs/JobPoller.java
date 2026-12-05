package com.abhi.dsaledger.jobs;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Drives the worker. JOBS_ENABLED=false turns it off (an API-only replica, or tests that run jobs by hand). */
@Component
@ConditionalOnProperty(name = "dsaledger.jobs.enabled", havingValue = "true", matchIfMissing = true)
class JobPoller {

    private final JobWorker worker;

    JobPoller(JobWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${dsaledger.jobs.poll-interval}")
    void poll() {
        worker.poll();
    }
}
