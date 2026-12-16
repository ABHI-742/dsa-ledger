package com.abhi.dsaledger.idempotency;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Hourly: forgets idempotency keys older than 24 hours. (Separate from the filter, which must not be proxied.) */
@Component
class IdempotencyPurge {

    private final JdbcClient jdbc;

    IdempotencyPurge(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Scheduled(cron = "0 23 * * * *")
    @SchedulerLock(name = "idempotency-purge")
    void purge() {
        jdbc.sql("DELETE FROM idempotency_key WHERE created_at < now() - interval '24 hours'").update();
    }
}
