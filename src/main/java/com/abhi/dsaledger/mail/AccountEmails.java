package com.abhi.dsaledger.mail;

import java.util.Map;

import com.abhi.dsaledger.notify.NotificationType;
import com.abhi.dsaledger.notify.Notifications;
import com.abhi.dsaledger.ratelimit.RateLimiter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Account emails, sent as notifications. Requests never send mail themselves, so a slow or failing mail server
 * cannot slow down a request, and a reset request takes the same time whether or not the address belongs to an
 * account. Links are created when the email is sent, so no usable token is ever stored. While one email of a kind
 * is pending for a user, asking again does not queue a second.
 */
@Service
public class AccountEmails {

    public enum Kind {
        VERIFY_EMAIL(NotificationType.VERIFY_EMAIL),
        PASSWORD_RESET(NotificationType.PASSWORD_RESET),
        PASSWORD_CHANGED_NOTICE(NotificationType.PASSWORD_CHANGED);

        final NotificationType type;

        Kind(NotificationType type) {
            this.type = type;
        }
    }

    private final Notifications notifications;
    static final int VERIFICATIONS_PER_ADDRESS = 3;

    private final JdbcClient jdbc;
    private final RateLimiter limiter;
    private final MeterRegistry meters;
    private final RateLimiter.Limit verificationsPerAddress = new RateLimiter.Limit("verify-address",
        VERIFICATIONS_PER_ADDRESS, java.time.Duration.ofDays(1), VERIFICATIONS_PER_ADDRESS);

    public AccountEmails(Notifications notifications, JdbcClient jdbc, RateLimiter limiter, MeterRegistry meters) {
        this.notifications = notifications;
        this.jdbc = jdbc;
        this.limiter = limiter;
        this.meters = meters;
    }

    /**
     * At most {@link #VERIFICATIONS_PER_ADDRESS} a day to one address, from any number of accounts: verification
     * links go to addresses nobody has confirmed yet, so they are the ones that could be used to flood an inbox.
     */
    public void sendVerification(long userId) {
        String address = jdbc.sql("SELECT email FROM app_user WHERE id = ?").param(userId)
            .query((rs, i) -> rs.getString(1)).list()
            .stream().findFirst().orElse(null);
        if (address != null && !limiter.check(verificationsPerAddress,
                "verify:" + sha256(address.trim().toLowerCase(java.util.Locale.ROOT))).allowed()) {
            meters.counter("dsaledger.notifications.queued", "type", "VERIFY_EMAIL", "outcome", "address_limit")
                .increment();
            return;
        }
        send(userId, Kind.VERIFY_EMAIL);
    }

    private static String sha256(String s) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public void sendPasswordReset(long userId) {
        send(userId, Kind.PASSWORD_RESET);
    }

    /**
     * To the current address and, while an email change can still be undone, to the previous one too: after a
     * takeover (address changed, then password) the owner hears about it at the address they still read.
     */
    public void sendPasswordChangedNotice(long userId) {
        send(userId, Kind.PASSWORD_CHANGED_NOTICE);
        jdbc.sql("SELECT previous_email FROM app_user WHERE id = ? AND previous_email_until > now()").param(userId)
            .query((rs, i) -> rs.getString(1)).list()
            .forEach(previous -> notifications.queue(userId, NotificationType.PASSWORD_CHANGED, Map.of(),
                Notifications.Key.collapsePending("PASSWORD_CHANGED:previous:" + userId).to(previous)));
    }

    void send(long userId, Kind kind) {
        notifications.queue(userId, kind.type, Map.of(),
            Notifications.Key.collapsePending(kind.type.name() + ":" + userId));
    }
}
