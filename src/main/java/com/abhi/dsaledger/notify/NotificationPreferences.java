package com.abhi.dsaledger.notify;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Which kinds of email each user gets, and the unsubscribe links that turn one kind off without signing in.
 *
 * <p>A link is {@code v2.<userId>.<KIND>.<expiresEpochSecond>.<mac>}, the MAC an HMAC-SHA256 keyed with the user's
 * random {@code unsubscribe_secret}. It turns off only the kind it was issued for (editing the kind breaks the MAC),
 * stops working after {@link #LINK_LIFETIME}, and dies when the secret is rotated, which a password change, a
 * password reset and "log out everywhere" do ({@link #rotateSecret}). Security kinds are required and have no link.
 * Links of the first format ({@code <userId>.<KIND>.<secret>}) are still honoured until they age out, but only for
 * activity kinds, since that format did not bind the kind.
 */
@Component
public class NotificationPreferences {

    static final Duration LINK_LIFETIME = Duration.ofDays(60);

    private static final Pattern TOKEN = Pattern.compile("v2\\.(\\d{1,19})\\.([A-Z_]{1,40})\\.(\\d{1,12})\\.([A-Za-z0-9_-]{43})");
    private static final Pattern LEGACY = Pattern.compile("(\\d{1,19})\\.([A-Z_]{1,40})\\.([0-9a-f]{32})");

    private final JdbcClient jdbc;
    private final Clock clock;

    public NotificationPreferences(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Required kinds are always on; the rest follow the user's choice, else their default. */
    public boolean enabled(long userId, NotificationType type) {
        if (type.required()) {
            return true;
        }
        return jdbc.sql("SELECT enabled FROM notification_preference WHERE user_id = ? AND type = ?").param(userId)
            .param(type.name()).query((rs, i) -> rs.getBoolean(1)).list()
            .stream().findFirst().orElse(type.defaultEnabled());
    }

    public Map<NotificationType, Boolean> all(long userId) {
        Map<NotificationType, Boolean> result = new EnumMap<>(NotificationType.class);
        for (NotificationType t : NotificationType.values()) {
            result.put(t, t.required() || t.defaultEnabled());
        }
        jdbc.sql("SELECT type, enabled FROM notification_preference WHERE user_id = ?").param(userId).query(rs -> {
            boolean on = rs.getBoolean(2);
            NotificationType.parse(rs.getString(1)).filter(t -> !t.required()).ifPresent(t -> result.put(t, on));
        });
        return result;
    }

    /** Callers check that no required kind is being turned off. */
    public void set(long userId, NotificationType type, boolean enabled) {
        jdbc.sql("""
            INSERT INTO notification_preference (user_id, type, enabled) VALUES (?, ?, ?)
            ON CONFLICT (user_id, type) DO UPDATE SET enabled = EXCLUDED.enabled
            """).param(userId).param(type.name()).param(enabled).update();
    }

    /** The token for an unsubscribe link, or empty for a kind that cannot be turned off. */
    public Optional<String> unsubscribeToken(long userId, NotificationType type) {
        if (type.required()) {
            return Optional.empty();
        }
        long expires = clock.instant().plus(LINK_LIFETIME).getEpochSecond();
        return secret(userId).map(s -> "v2." + userId + "." + type.name() + "." + expires + "."
            + mac(s, userId, type, expires));
    }

    /** Invalidates every unsubscribe link the user has been sent. */
    public void rotateSecret(long userId) {
        jdbc.sql("UPDATE app_user SET unsubscribe_secret = replace(gen_random_uuid()::text, '-', '') WHERE id = ?")
            .param(userId).update();
    }

    /** Turns off the kind a valid link names, and returns it; empty for a malformed, forged or outdated link. */
    public Optional<NotificationType> unsubscribe(String token) {
        if (token == null) {
            return Optional.empty();
        }
        Optional<Parsed> parsed = parseV2(token.trim()).or(() -> parseLegacy(token.trim()));
        parsed.ifPresent(p -> set(p.userId(), p.type(), false));
        return parsed.map(Parsed::type);
    }

    private record Parsed(long userId, NotificationType type) {
    }

    private Optional<Parsed> parseV2(String token) {
        Matcher m = TOKEN.matcher(token);
        if (!m.matches()) {
            return Optional.empty();
        }
        try {
            long userId = Long.parseLong(m.group(1));
            long expires = Long.parseLong(m.group(3));
            Optional<NotificationType> type = NotificationType.parse(m.group(2)).filter(t -> !t.required());
            if (type.isEmpty() || clock.instant().getEpochSecond() > expires) {
                return Optional.empty();
            }
            return secret(userId)
                .filter(s -> equal(mac(s, userId, type.get(), expires), m.group(4)))
                .map(s -> new Parsed(userId, type.get()));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private Optional<Parsed> parseLegacy(String token) {
        Matcher m = LEGACY.matcher(token);
        if (!m.matches()) {
            return Optional.empty();
        }
        try {
            long userId = Long.parseLong(m.group(1));
            Optional<NotificationType> type = NotificationType.parse(m.group(2))
                .filter(t -> !t.required() && t.category() == NotificationType.Category.ACTIVITY);
            if (type.isEmpty()) {
                return Optional.empty();
            }
            return secret(userId).filter(s -> equal(s, m.group(3))).map(s -> new Parsed(userId, type.get()));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static String mac(String secret, long userId, NotificationType type, long expires) {
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
            byte[] out = hmac.doFinal((userId + "|" + type.name() + "|" + expires).getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(out);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean equal(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.US_ASCII), b.getBytes(StandardCharsets.US_ASCII));
    }

    private Optional<String> secret(long userId) {
        return jdbc.sql("SELECT unsubscribe_secret FROM app_user WHERE id = ?").param(userId)
            .query((rs, i) -> rs.getString(1)).list()
            .stream().findFirst();
    }
}
