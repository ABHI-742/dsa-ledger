package com.abhi.dsaledger.notify;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Which kinds of email each user gets, and the unsubscribe links that turn one kind off without signing in.
 * A link names the user, the kind and the user's random {@code unsubscribe_secret}; it can do nothing else.
 */
@Component
public class NotificationPreferences {

    private static final Pattern TOKEN = Pattern.compile("(\\d{1,19})\\.([A-Z_]{1,40})\\.([0-9a-f]{32})");

    private final JdbcTemplate jdbc;

    public NotificationPreferences(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Required kinds are always on; the rest follow the user's choice, else their default. */
    public boolean enabled(long userId, NotificationType type) {
        if (type.required()) {
            return true;
        }
        return jdbc.query("SELECT enabled FROM notification_preference WHERE user_id = ? AND type = ?",
                (rs, i) -> rs.getBoolean(1), userId, type.name())
            .stream().findFirst().orElse(type.defaultEnabled());
    }

    public Map<NotificationType, Boolean> all(long userId) {
        Map<NotificationType, Boolean> result = new EnumMap<>(NotificationType.class);
        for (NotificationType t : NotificationType.values()) {
            result.put(t, t.required() || t.defaultEnabled());
        }
        jdbc.query("SELECT type, enabled FROM notification_preference WHERE user_id = ?", rs -> {
            boolean on = rs.getBoolean(2);
            NotificationType.parse(rs.getString(1)).filter(t -> !t.required()).ifPresent(t -> result.put(t, on));
        }, userId);
        return result;
    }

    /** Callers check that no required kind is being turned off. */
    public void set(long userId, NotificationType type, boolean enabled) {
        jdbc.update("""
            INSERT INTO notification_preference (user_id, type, enabled) VALUES (?, ?, ?)
            ON CONFLICT (user_id, type) DO UPDATE SET enabled = EXCLUDED.enabled
            """, userId, type.name(), enabled);
    }

    /** The token for an unsubscribe link, or empty for a kind that cannot be turned off. */
    public Optional<String> unsubscribeToken(long userId, NotificationType type) {
        if (type.required()) {
            return Optional.empty();
        }
        return secret(userId).map(s -> userId + "." + type.name() + "." + s);
    }

    /** Turns off the kind a valid link names, and returns it; empty for a malformed, forged or outdated link. */
    public Optional<NotificationType> unsubscribe(String token) {
        Matcher m = token == null ? null : TOKEN.matcher(token.trim());
        if (m == null || !m.matches()) {
            return Optional.empty();
        }
        long userId;
        try {
            userId = Long.parseLong(m.group(1));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        Optional<NotificationType> type = NotificationType.parse(m.group(2)).filter(t -> !t.required());
        Optional<String> secret = secret(userId);
        if (type.isEmpty() || secret.isEmpty() || !MessageDigest.isEqual(
                secret.get().getBytes(StandardCharsets.US_ASCII), m.group(3).getBytes(StandardCharsets.US_ASCII))) {
            return Optional.empty();
        }
        set(userId, type.get(), false);
        return type;
    }

    private Optional<String> secret(long userId) {
        return jdbc.query("SELECT unsubscribe_secret FROM app_user WHERE id = ?", (rs, i) -> rs.getString(1), userId)
            .stream().findFirst();
    }
}
