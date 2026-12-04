package com.abhi.dsaledger.sync;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Periodic sync of all linked accounts. Off by default (LEETCODE_SYNC_ENABLED=true turns it on). */
@Component
@ConditionalOnProperty(name = "dsaledger.leetcode.sync-enabled", havingValue = "true")
public class SyncScheduler {

    private static final Logger log = LoggerFactory.getLogger(SyncScheduler.class);

    private final LeetCodeSyncService sync;

    public SyncScheduler(LeetCodeSyncService sync) {
        this.sync = sync;
    }

    @Scheduled(initialDelayString = "PT1M", fixedDelayString = "${dsaledger.leetcode.sync-interval}")
    public void run() {
        int ok = sync.syncAll();
        log.info("Scheduled LeetCode sync finished, {} users synced", ok);
    }
}
