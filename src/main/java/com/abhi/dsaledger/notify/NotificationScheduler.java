package com.abhi.dsaledger.notify;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.IsoFields;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.insights.UserTimeZones;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Hourly, on one instance (ShedLock): queues streak reminders for users whose local time just reached the reminder
 * hour, and weekly digests for those at the digest day and hour. Only users who opted in and have a verified address
 * are considered. Each message has a dedupe key (user and local date, or user and ISO week), so a run repeated after
 * a crash, or two runs in one hour, never sends twice. Whether a reminder still applies (nothing solved today, a
 * streak to keep) is decided when it is sent.
 */
@Component
public class NotificationScheduler {

    public record Run(int reminders, int digests) {
    }

    private static final Logger log = LoggerFactory.getLogger(NotificationScheduler.class);

    private record Candidate(long userId, String timeZone) {
    }

    private final JdbcTemplate jdbc;
    private final Notifications notifications;
    private final DsaLedgerProperties.Notifications config;

    public NotificationScheduler(JdbcTemplate jdbc, Notifications notifications, DsaLedgerProperties props) {
        this.jdbc = jdbc;
        this.notifications = notifications;
        this.config = props.notifications();
    }

    @Scheduled(cron = "0 1 * * * *")
    @SchedulerLock(name = "notification-schedules", lockAtLeastFor = "PT1M")
    public void hourly() {
        if (!config.schedulesEnabled()) {
            return;
        }
        Run run = runAt(Instant.now());
        if (run.reminders() + run.digests() > 0) {
            log.info("Queued {} streak reminders and {} weekly digests", run.reminders(), run.digests());
        }
    }

    /** Queues what is due at {@code now}. Public so tests can pick the moment. */
    public Run runAt(Instant now) {
        int reminders = 0;
        for (Candidate c : optedIn(NotificationType.STREAK_REMINDER)) {
            ZonedDateTime local = now.atZone(zone(c));
            if (local.getHour() == config.reminderHour() && notifications.queue(c.userId(),
                    NotificationType.STREAK_REMINDER, Map.of(),
                    Notifications.Key.once("streak:" + c.userId() + ":" + local.toLocalDate())).isPresent()) {
                reminders++;
            }
        }
        int digests = 0;
        for (Candidate c : optedIn(NotificationType.WEEKLY_DIGEST)) {
            ZonedDateTime local = now.atZone(zone(c));
            LocalDate day = local.toLocalDate();
            if (day.getDayOfWeek() == config.digestDay() && local.getHour() == config.digestHour()
                    && notifications.queue(c.userId(), NotificationType.WEEKLY_DIGEST, Map.of(),
                    Notifications.Key.once("digest:" + c.userId() + ":" + day.get(IsoFields.WEEK_BASED_YEAR) + "-W"
                        + day.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR))).isPresent()) {
                digests++;
            }
        }
        return new Run(reminders, digests);
    }

    /** Deletes delivery records past the retention period. */
    @Scheduled(cron = "0 37 4 * * *")
    @SchedulerLock(name = "notification-purge")
    public void purgeOld() {
        int n = jdbc.update("DELETE FROM notification WHERE status <> 'PENDING' AND created_at < ?",
            Timestamp.from(Instant.now().minus(config.retention())));
        log.info("Purged {} notifications older than {}", n, config.retention());
    }

    private List<Candidate> optedIn(NotificationType type) {
        return jdbc.query("""
            SELECT u.id, u.time_zone FROM app_user u
            JOIN notification_preference p ON p.user_id = u.id AND p.type = ? AND p.enabled
            WHERE u.email IS NOT NULL AND u.email_verified_at IS NOT NULL
            ORDER BY u.id
            """, (rs, i) -> new Candidate(rs.getLong(1), rs.getString(2)), type.name());
    }

    private static ZoneId zone(Candidate c) {
        return UserTimeZones.parse(c.timeZone()).orElse(java.time.ZoneOffset.UTC);
    }
}
