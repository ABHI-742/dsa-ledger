package com.abhi.dsaledger.jobs;

import java.time.Duration;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Deletes finished jobs: DONE after 7 days, DEAD after 30 (kept longer so someone can look at them). */
@Component
public class JobJanitor {

    private static final Logger log = LoggerFactory.getLogger(JobJanitor.class);

    private final JobQueue queue;

    public JobJanitor(JobQueue queue) {
        this.queue = queue;
    }

    @Scheduled(cron = "0 17 3 * * *")
    @SchedulerLock(name = "job-purge")
    public void purge() {
        int n = queue.purgeFinished(Duration.ofDays(7), Duration.ofDays(30));
        log.info("Purged {} finished jobs", n);
    }
}
