package com.abhi.dsaledger.notify;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import com.abhi.dsaledger.user.AppUserRepository;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Tells account owners about security events: a sign-in from a browser not seen before, a lockout after wrong
 * passwords, a stolen session, an email change. Each alert is queued in its own transaction, because the request
 * that triggers it often fails on purpose (a refused login), and a failure to queue is logged, never thrown:
 * a broken alert must not break sign-in.
 */
@Component
public class SecurityAlerts {

    private static final Logger log = LoggerFactory.getLogger(SecurityAlerts.class);

    private final Notifications notifications;
    private final AppUserRepository users;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate newTx;
    private final MeterRegistry meters;

    public SecurityAlerts(Notifications notifications, AppUserRepository users, JdbcTemplate jdbc,
                          PlatformTransactionManager txManager, MeterRegistry meters) {
        this.notifications = notifications;
        this.users = users;
        this.jdbc = jdbc;
        this.newTx = new TransactionTemplate(txManager);
        this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.meters = meters;
    }

    /**
     * Call before recording a successful login. Alerts when the account has signed in before, but never from this
     * browser (same User-Agent) within the audit log's retention. The first login of an account alerts no one.
     */
    public void beforeSuccessfulLogin(long userId, String purpose) {
        if (!"login".equals(purpose)) {
            return; // re-entering the password to change it is not a new sign-in
        }
        HttpServletRequest request = currentRequest();
        String userAgent = request == null ? null : request.getHeader("User-Agent");
        String ip = request == null ? null : request.getRemoteAddr();
        safely("new sign-in", () -> {
            Boolean[] seen = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM security_event WHERE user_id = ? AND type = 'LOGIN_SUCCEEDED'),
                       EXISTS (SELECT 1 FROM security_event WHERE user_id = ? AND type = 'LOGIN_SUCCEEDED'
                                                             AND user_agent IS NOT DISTINCT FROM ?)
                """, (rs, i) -> new Boolean[] {rs.getBoolean(1), rs.getBoolean(2)}, userId, userId,
                truncate(userAgent, 200));
            if (!seen[0] || seen[1]) {
                return;
            }
            notifications.queue(userId, NotificationType.NEW_SIGN_IN,
                Map.of("browser", userAgent == null ? "unknown" : truncate(userAgent, 200),
                    "ip", ip == null ? "unknown" : ip, "at", Instant.now().toString()),
                Notifications.Key.once("new-sign-in:" + userId + ":" + hash(userAgent)));
        });
    }

    /** At most one lockout email per account and hour, however many guesses keep extending the lock. */
    public void lockedOut(String username, long lockSeconds) {
        HttpServletRequest request = currentRequest();
        String ip = request == null ? "unknown" : request.getRemoteAddr();
        safely("lockout", () -> users.findByUsernameIgnoreCase(username).ifPresent(u ->
            notifications.queue(u.getId(), NotificationType.ACCOUNT_LOCKED,
                Map.of("lockSeconds", lockSeconds, "ip", ip),
                Notifications.Key.once("locked:" + u.getId() + ":" + Instant.now().getEpochSecond() / 3600))));
    }

    public void sessionReused(long userId, UUID session, int revokedTokens) {
        safely("session reuse", () -> notifications.queue(userId, NotificationType.SESSION_REUSED,
            Map.of("revokedTokens", revokedTokens), Notifications.Key.once("session-reused:" + session)));
    }

    /** Sent to the previous address, and only if it was verified: an unverified one may not be the owner's. */
    public void emailChanged(long userId, String previousVerifiedAddress, String newAddress) {
        if (previousVerifiedAddress == null || previousVerifiedAddress.equalsIgnoreCase(newAddress)) {
            return;
        }
        safely("email change", () -> notifications.queue(userId, NotificationType.EMAIL_CHANGED,
            Map.of("newAddress", NotificationTemplates.mask(newAddress)),
            Notifications.Key.none().to(previousVerifiedAddress)));
    }

    private void safely(String what, Runnable alert) {
        try {
            newTx.executeWithoutResult(s -> alert.run());
        } catch (RuntimeException e) {
            meters.counter("dsaledger.notifications.alert_failures").increment();
            log.error("Could not queue the {} alert: {}", what, e.getMessage());
        }
    }

    private static HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a ? a.getRequest() : null;
    }

    private static String hash(String s) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest((s == null ? "" : s).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
