package com.abhi.dsaledger.jobs;

import javax.sql.DataSource;

import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import net.javacrumbs.shedlock.spring.annotation.EnableSchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * ShedLock: a {@code @SchedulerLock} task runs on one instance at a time, whatever the replica count.
 * The lock is a row in the shedlock table, timed by the database clock so instance clock skew does not matter.
 * The job worker's poll loop is deliberately not locked: every instance should take jobs.
 */
@Configuration
@EnableSchedulerLock(defaultLockAtMostFor = "PT10M")
public class SchedulingConfig {

    @Bean
    LockProvider lockProvider(DataSource dataSource) {
        return new JdbcTemplateLockProvider(JdbcTemplateLockProvider.Configuration.builder()
            .withJdbcTemplate(new JdbcTemplate(dataSource))
            .usingDbTime()
            .build());
    }

    /** {@code @Scheduled} tasks (polling, purges, syncs, reminders); tests turn them off and call them directly. */
    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "dsaledger.scheduling.enabled", havingValue = "true", matchIfMissing = true)
    static class Scheduling {
    }
}
