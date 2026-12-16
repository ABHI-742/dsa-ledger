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
import org.springframework.jdbc.core.simple.JdbcClient;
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

    private final JdbcClient jdbc;
    private final Notifications notifications;
    private final DsaLedgerProperties.Notifications config;

    public NotificationScheduler(JdbcClient jdbc, Notifications notifications, DsaLedgerProperties props) {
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

    /**
     * How many hours after its time a reminder or digest is still sent. A run missed during a deploy (or held up by
     * a lock left behind) is caught up by the next hourly run; the per-day and per-week keys keep it to one.
     */
    static final int CATCH_UP_HOURS = 3;

    /** Queues what is due at {@code now}. Public so tests can pick the moment. */
    public Run runAt(Instant now) {
        int reminders = 0;
        for (Candidate c : optedIn(NotificationType.STREAK_REMINDER)) {
            ZonedDateTime local = now.atZone(zone(c));
            if (within(local.getHour(), config.reminderHour()) && notifications.queue(c.userId(),
                    NotificationType.STREAK_REMINDER, Map.of(),
                    Notifications.Key.once("streak:" + c.userId() + ":" + local.toLocalDate())).isPresent()) {
                reminders++;
            }
        }
        for (Candidate c : optedIn(NotificationType.REVIEW_DUE)) {
            ZonedDateTime local = now.atZone(zone(c));
            // Queued only when something is due now in the learner's day; the email re-checks when it is sent.
            if (within(local.getHour(), config.reminderHour()) && dueReviews(c.userId(), local.toLocalDate()) > 0) {
                notifications.queue(c.userId(), NotificationType.REVIEW_DUE,
                    Map.of("due", dueReviews(c.userId(), local.toLocalDate())),
                    Notifications.Key.once("reviews:" + c.userId() + ":" + local.toLocalDate()));
            }
        }
        assignmentsDueSoon(now);
        int digests = 0;
        for (Candidate c : optedIn(NotificationType.WEEKLY_DIGEST)) {
            ZonedDateTime local = now.atZone(zone(c));
            LocalDate day = local.toLocalDate();
            if (day.getDayOfWeek() == config.digestDay() && within(local.getHour(), config.digestHour())
                    && notifications.queue(c.userId(), NotificationType.WEEKLY_DIGEST, Map.of(),
                    Notifications.Key.once("digest:" + c.userId() + ":" + day.get(IsoFields.WEEK_BASED_YEAR) + "-W"
                        + day.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR))).isPresent()) {
                digests++;
            }
        }
        return new Run(reminders, digests);
    }

    private int dueReviews(long userId, LocalDate today) {
        return jdbc.sql("SELECT count(*) FROM review_card WHERE user_id = ? AND due_on <= ?").param(userId)
            .param(java.sql.Date.valueOf(today)).query(Integer.class).single();
    }

    /**
     * Assignments due within a day: each member with unsolved problems in it is told once. The assignment is then
     * marked, so later runs skip it; members who join after that are not told.
     */
    void assignmentsDueSoon(Instant now) {
        List<Map<String, Object>> due = jdbc.sql("""
            SELECT a.id, a.title, a.due_at, c.name FROM cohort_assignment a JOIN cohort c ON c.id = a.cohort_id
            WHERE NOT a.due_soon_notified AND a.due_at > ? AND a.due_at <= ?
            """).param(java.sql.Timestamp.from(now)).param(java.sql.Timestamp.from(now.plus(java.time.Duration.ofDays(1)))).query().listOfRows();
        for (Map<String, Object> a : due) {
            long id = ((Number) java.util.Objects.requireNonNull(a.get("id"))).longValue();
            List<Map<String, Object>> members = jdbc.sql("""
                SELECT m.user_id, count(*) FILTER (WHERE s.problem_id IS NULL) AS remaining
                FROM cohort_assignment ca
                JOIN cohort_member m ON m.cohort_id = ca.cohort_id
                JOIN cohort_assignment_problem p ON p.assignment_id = ca.id
                LEFT JOIN solved_problem s ON s.user_id = m.user_id AND s.problem_id = p.problem_id
                WHERE ca.id = ?
                GROUP BY m.user_id
                """).param(id).query().listOfRows();
            String dueAt = ((java.sql.Timestamp) java.util.Objects.requireNonNull(a.get("due_at"))).toInstant()
                .toString();
            for (Map<String, Object> m : members) {
                long remaining = ((Number) java.util.Objects.requireNonNull(m.get("remaining"))).longValue();
                if (remaining > 0) {
                    notifications.queue(((Number) java.util.Objects.requireNonNull(m.get("user_id"))).longValue(),
                        NotificationType.ASSIGNMENT_DUE_SOON,
                        Map.of("title", a.get("title"), "cohort", a.get("name"), "dueAt", dueAt,
                            "remaining", remaining),
                        Notifications.Key.once("assignment-due:" + id + ":" + m.get("user_id")));
                }
            }
            jdbc.sql("UPDATE cohort_assignment SET due_soon_notified = true WHERE id = ?").param(id).update();
        }
    }

    private static boolean within(int hour, int start) {
        return hour >= start && hour < start + CATCH_UP_HOURS;
    }

    /**
     * Daily upkeep, on whether or not the schedules are enabled: deletes delivery records past the retention
     * period, and marks FAILED any notification still PENDING a day later with no job left to send it (its job
     * was lost), so it shows in the log and its dedupe key no longer blocks a new one forever.
     */
    @Scheduled(cron = "0 37 4 * * *")
    @SchedulerLock(name = "notification-purge")
    public void purgeOld() {
        int stranded = jdbc.sql("""
            UPDATE notification n SET status = 'FAILED', reason = 'no job left to send it'
            WHERE n.status = 'PENDING' AND n.created_at < now() - interval '1 day'
              AND NOT EXISTS (SELECT 1 FROM job j WHERE j.dedupe_key = 'notification:' || n.id
                                                    AND j.status IN ('QUEUED', 'RUNNING'))
            """).update();
        int n = jdbc.sql("DELETE FROM notification WHERE status <> 'PENDING' AND created_at < ?")
            .param(Timestamp.from(Instant.now().minus(config.retention()))).update();
        log.info("Purged {} notifications older than {}; marked {} stranded ones failed", n, config.retention(),
            stranded);
    }

    private List<Candidate> optedIn(NotificationType type) {
        return jdbc.sql("""
            SELECT u.id, u.time_zone FROM app_user u
            JOIN notification_preference p ON p.user_id = u.id AND p.type = ? AND p.enabled
            WHERE u.email IS NOT NULL AND u.email_verified_at IS NOT NULL
            ORDER BY u.id
            """).param(type.name()).query((rs, i) -> new Candidate(rs.getLong(1), rs.getString(2))).list();
    }

    private static ZoneId zone(Candidate c) {
        return UserTimeZones.parse(c.timeZone()).orElse(java.time.ZoneOffset.UTC);
    }
}
