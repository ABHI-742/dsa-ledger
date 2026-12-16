package com.abhi.dsaledger.notify;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.abhi.dsaledger.jobs.JobQueue;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * The one way the app sends a message. {@link #queue} records a notification and queues the job that delivers it
 * ({@link NotificationJob}); it joins the caller's transaction, so a notification exists exactly when the change
 * that caused it was committed. Nothing is sent from the request, so a slow mail server never slows one down.
 *
 * <p>Delivery is at least once: a crash after the mail server accepted a message but before it was marked sent
 * sends it again on retry.
 */
@Service
public class Notifications {

    /**
     * How repeats are handled. {@code dedupeKey}: at most one notification with this key, ever (one reminder per
     * user and day). {@code collapseKey}: at most one pending (repeated reset requests while one is queued send one
     * email). {@code recipient}: send to this address instead of the account's current one.
     */
    public record Key(@Nullable String dedupeKey, @Nullable String collapseKey, @Nullable String recipient) {

        public static Key none() {
            return new Key(null, null, null);
        }

        public static Key once(String dedupeKey) {
            return new Key(dedupeKey, null, null);
        }

        public static Key collapsePending(String collapseKey) {
            return new Key(null, collapseKey, null);
        }

        public Key to(String address) {
            return new Key(dedupeKey, collapseKey, address);
        }
    }

    private final JdbcClient jdbc;
    private final JobQueue jobs;
    private final NotificationPreferences preferences;
    private final ObjectMapper json;
    private final MeterRegistry meters;

    /** Sending is retried with backoff; a mail server down for longer leaves the notification FAILED. */
    static final int MAX_ATTEMPTS = 5;

    public Notifications(JdbcClient jdbc, JobQueue jobs, NotificationPreferences preferences, ObjectMapper json,
                         MeterRegistry meters) {
        this.jdbc = jdbc;
        this.jobs = jobs;
        this.preferences = preferences;
        this.json = json;
        this.meters = meters;
    }

    /**
     * Records the notification and queues its delivery. Returns its id, or empty when nothing was queued: the user
     * turned this kind off, or the key says it was already sent or is already pending.
     */
    @org.springframework.transaction.annotation.Transactional // the row and its job together, or neither
    public Optional<Long> queue(long userId, NotificationType type, Map<String, ?> params, Key key) {
        if (!type.required() && !preferences.enabled(userId, type)) {
            meters.counter("dsaledger.notifications.queued", "type", type.name(), "outcome", "turned_off").increment();
            return Optional.empty();
        }
        // The inbox copy goes to the account, so not for a message addressed elsewhere (the old address).
        Optional<Long> inApp = type.inApp() && key.recipient() == null ? inbox(userId, type, params, key)
            : Optional.empty();
        if (!type.email()) {
            return inApp;
        }
        List<Long> inserted = jdbc.sql("""
            INSERT INTO notification (user_id, type, recipient, params, dedupe_key, collapse_key)
            VALUES (?, ?, ?, ?::jsonb, ?, ?)
            ON CONFLICT DO NOTHING
            RETURNING id
            """).param(userId).param(type.name()).param(key.recipient()).param(write(params)).param(key.dedupeKey()).param(key.collapseKey())
            .query(Long.class).list();
        if (inserted.isEmpty()) {
            meters.counter("dsaledger.notifications.queued", "type", type.name(), "outcome", "duplicate").increment();
            return Optional.empty();
        }
        long id = inserted.get(0);
        jobs.enqueue(NotificationJob.TYPE, Map.of("notificationId", id), userId, NotificationJob.TYPE + ":" + id,
            MAX_ATTEMPTS);
        meters.counter("dsaledger.notifications.queued", "type", type.name(), "outcome", "queued").increment();
        return Optional.of(id);
    }

    /** Writes the in-app copy, already SENT: it needs no delivery. */
    private Optional<Long> inbox(long userId, NotificationType type, Map<String, ?> params, Key key) {
        InboxText.Text text = InboxText.of(type, params);
        List<Long> ids = jdbc.sql("""
            INSERT INTO notification (user_id, type, channel, status, subject, body, params, dedupe_key, sent_at)
            VALUES (?, ?, 'IN_APP', 'SENT', ?, ?, ?::jsonb, ?, now())
            ON CONFLICT DO NOTHING
            RETURNING id
            """).param(userId).param(type.name()).param(text.title()).param(text.body()).param(write(params)).param(key.dedupeKey() == null ? null : "inapp:" + key.dedupeKey())
            .query(Long.class).list();
        meters.counter("dsaledger.notifications.queued", "type", type.name(), "outcome",
            ids.isEmpty() ? "duplicate" : "in_app").increment();
        return ids.stream().findFirst();
    }

    public Optional<Long> queue(long userId, NotificationType type, Map<String, ?> params) {
        return queue(userId, type, params, Key.none());
    }

    private String write(Map<String, ?> params) {
        try {
            return json.writeValueAsString(params == null ? Map.of() : params);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("notification params are not serialisable", e);
        }
    }
}
