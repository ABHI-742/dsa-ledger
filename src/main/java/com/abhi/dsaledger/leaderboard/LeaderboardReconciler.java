package com.abhi.dsaledger.leaderboard;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Rebuilds the Redis leaderboard from Postgres at startup; the job scheduler also runs it periodically. */
@Component
public class LeaderboardReconciler {

    private static final Logger log = LoggerFactory.getLogger(LeaderboardReconciler.class);

    private final LeaderboardIndex index;

    public LeaderboardReconciler(LeaderboardIndex index) {
        this.index = index;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        reconcile();
    }

    /** Repairs drift (a Redis write lost to an outage, a Redis restart without persistence). */
    @Scheduled(initialDelayString = "PT10M", fixedDelayString = "PT10M")
    @SchedulerLock(name = "leaderboard-reconcile", lockAtLeastFor = "PT1M")
    public void scheduled() {
        reconcile();
    }

    public void reconcile() {
        int n = index.rebuild();
        if (n >= 0) {
            log.info("Leaderboard index rebuilt from Postgres: {} users", n);
        }
    }
}
