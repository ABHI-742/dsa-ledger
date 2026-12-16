package com.abhi.dsaledger.notify;

import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.jobs.JobHandler;
import com.abhi.dsaledger.mail.Mailer;
import com.abhi.dsaledger.user.AppUser;
import com.abhi.dsaledger.user.AppUserRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Job "notification" {notificationId}: delivers one notification by email. Decides at send time whether it still
 * applies (the user may have turned the kind off, changed or lost their address), renders it, sends it, and records
 * the outcome on the notification row. A failed send is retried by the job queue; after the last attempt the
 * notification is FAILED.
 */
@Component
public class NotificationJob implements JobHandler {

    public static final String TYPE = "notification";

    record Row(long id, Long userId, String type, String status, String recipient, JsonNode params, Instant createdAt) {
    }

    private final JdbcClient jdbc;
    private final AppUserRepository users;
    private final NotificationPreferences preferences;
    private final NotificationTemplates templates;
    private final Mailer mailer;
    private final ObjectMapper json;
    private final MeterRegistry meters;

    public NotificationJob(JdbcClient jdbc, AppUserRepository users, NotificationPreferences preferences,
                           NotificationTemplates templates, Mailer mailer, ObjectMapper json, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.users = users;
        this.preferences = preferences;
        this.templates = templates;
        this.mailer = mailer;
        this.json = json;
        this.meters = meters;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Object handle(JsonNode payload, Context ctx) throws Exception {
        long id = payload.path("notificationId").asLong();
        Row row = find(id);
        if (row == null) {
            return Map.of("status", "GONE"); // the account was deleted with its notifications
        }
        if (!row.status().equals("PENDING")) {
            return Map.of("status", row.status()); // a retry after the send was recorded
        }
        NotificationType type = NotificationType.parse(row.type()).orElse(null);
        AppUser user = row.userId() == null ? null : users.findById(row.userId()).orElse(null);
        if (type == null || user == null) {
            return skip(row, type == null ? "unknown type" : "no such user");
        }
        if (!type.required() && !preferences.enabled(user.getId(), type)) {
            return skip(row, "turned off");
        }
        // A fixed recipient was chosen (and was verified) when the notification was created.
        String to = row.recipient() != null ? row.recipient() : user.getEmail();
        if (to == null) {
            return skip(row, "no email address");
        }
        if (row.recipient() == null && !user.isEmailVerified() && !type.allowsUnverifiedAddress()) {
            return skip(row, "address not verified");
        }
        NotificationTemplates.Outcome outcome = templates.render(type, user, row.params(), row.id());
        if (outcome instanceof NotificationTemplates.Skip s) {
            return skip(row, s.reason());
        }
        NotificationTemplates.Message m = (NotificationTemplates.Message) outcome;
        try {
            mailer.send(new Mailer.Email(to, m.subject(), m.body(), m.headers()));
        } catch (RuntimeException e) {
            jdbc.sql("UPDATE notification SET reason = ? WHERE id = ?").param(truncate(e.getMessage()))
                .param(id).update();
            meters.counter("dsaledger.notifications", "type", row.type(), "outcome", "send_error").increment();
            throw e;
        }
        jdbc.sql("""
            UPDATE notification SET status = 'SENT', recipient = ?, subject = ?, reason = NULL, sent_at = now()
            WHERE id = ?
            """).param(to).param(truncate(m.subject(), 200)).param(id).update();
        meters.counter("dsaledger.notifications", "type", row.type(), "outcome", "sent").increment();
        meters.timer("dsaledger.notifications.delay", "type", row.type())
            .record(Duration.between(row.createdAt(), Instant.now()));
        return Map.of("status", "SENT", "type", row.type());
    }

    @Override
    public void onDead(JsonNode payload, @Nullable String error) {
        long id = payload.path("notificationId").asLong();
        List<String> types = jdbc.sql("""
            UPDATE notification SET status = 'FAILED', reason = ? WHERE id = ? AND status = 'PENDING' RETURNING type
            """).param(truncate(error)).param(id).query(String.class).list();
        types.forEach(t -> meters.counter("dsaledger.notifications", "type", t, "outcome", "failed").increment());
    }

    private Map<String, Object> skip(Row row, String reason) {
        jdbc.sql("UPDATE notification SET status = 'SKIPPED', reason = ? WHERE id = ? AND status = 'PENDING'")
            .param(reason).param(row.id()).update();
        meters.counter("dsaledger.notifications", "type", row.type(), "outcome", "skipped").increment();
        return Map.of("status", "SKIPPED", "type", row.type(), "reason", reason);
    }

    private @Nullable Row find(long id) {
        return jdbc.sql("""
            SELECT id, user_id, type, status, recipient, params::text, created_at FROM notification WHERE id = ?
            """).param(id).query((rs, i) -> new Row(rs.getLong(1), (Long) rs.getObject(2), rs.getString(3), rs.getString(4),
            rs.getString(5), read(rs.getString(6)), rs.getTimestamp(7).toInstant())).list()
            .stream().findFirst().orElse(null);
    }

    private JsonNode read(String text) {
        try {
            return json.readTree(text == null ? "{}" : text);
        } catch (Exception e) {
            return json.createObjectNode();
        }
    }

    private static @Nullable String truncate(@Nullable String s) {
        return truncate(s, 300);
    }

    private static @Nullable String truncate(@Nullable String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
