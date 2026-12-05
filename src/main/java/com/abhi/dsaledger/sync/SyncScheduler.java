package com.abhi.dsaledger.sync;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically queues a sync job for every linked account. Off by default (LEETCODE_SYNC_ENABLED=true).
 * ShedLock makes one instance do the enqueuing; the jobs themselves spread across all instances' workers.
 */
@Component
@ConditionalOnProperty(name = "dsaledger.leetcode.sync-enabled", havingValue = "true")
public class SyncScheduler {

    private static final Logger log = LoggerFactory.getLogger(SyncScheduler.class);

    private final LeetCodeSyncService sync;

    public SyncScheduler(LeetCodeSyncService sync) {
        this.sync = sync;
    }

    @Scheduled(initialDelayString = "PT1M", fixedDelayString = "${dsaledger.leetcode.sync-interval}")
    @SchedulerLock(name = "leetcode-sync-all", lockAtLeastFor = "PT1M")
    public void run() {
        log.info("Queued LeetCode sync for {} linked users", sync.enqueueAll());
    }
}
