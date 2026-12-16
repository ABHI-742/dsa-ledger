package com.abhi.dsaledger.auth;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import com.abhi.dsaledger.config.ServerKeys;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Single-use tokens sent by email: 256 random bits, stored only as SHA-256, bound to a purpose, a user and the
 * address the link was sent to, and expiring. Issuing a new one cancels the user's earlier unused ones for the
 * same purpose, so only the latest link works.
 */
@Service
public class AccountTokens {

    public enum Purpose { PASSWORD_RESET, VERIFY_EMAIL, REVERT_EMAIL }

    public record Token(long id, long userId, String email) {
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final ServerKeys keys;

    public AccountTokens(JdbcTemplate jdbc, ServerKeys keys) {
        this.jdbc = jdbc;
        this.keys = keys;
    }

    /**
     * The token for the link in one email. Re-rendering the same email (a retried send, or a second worker after a
     * lost lease) gives the same token and leaves it as it was, instead of cancelling the link in a copy that may
     * already have arrived. The token is derived from the notification id under a server key, so it can be
     * produced again without ever being stored.
     */
    @Transactional
    public String issueFor(long notificationId, long userId, Purpose purpose, String email, Duration ttl) {
        String token = keys.mac("account-token", notificationId + "|" + purpose.name());
        String hash = RefreshTokenService.hash(token);
        Boolean already = jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM account_token WHERE notification_id = ? AND purpose = ? AND token_hash = ?)",
            Boolean.class, notificationId, purpose.name(), hash);
        if (Boolean.TRUE.equals(already)) {
            return token;
        }
        cancel(userId, purpose);
        jdbc.update("""
            INSERT INTO account_token (user_id, purpose, token_hash, email, expires_at, notification_id)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (notification_id, purpose) WHERE notification_id IS NOT NULL DO UPDATE
                SET token_hash = EXCLUDED.token_hash, used_at = NULL, expires_at = EXCLUDED.expires_at
            """, userId, purpose.name(), hash, email, Timestamp.from(Instant.now().plus(ttl)), notificationId);
        return token;
    }

    @Transactional
    public String issue(long userId, Purpose purpose, String email, Duration ttl) {
        cancel(userId, purpose);
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        jdbc.update("""
            INSERT INTO account_token (user_id, purpose, token_hash, email, expires_at) VALUES (?, ?, ?, ?, ?)
            """, userId, purpose.name(), RefreshTokenService.hash(token), email, Timestamp.from(Instant.now().plus(ttl)));
        return token;
    }

    /** The token if it exists for this purpose, is unused and has not expired. Does not use it up. */
    public Optional<Token> find(String token, Purpose purpose) {
        if (token == null || token.length() > 100) {
            return Optional.empty();
        }
        List<Token> rows = jdbc.query("""
            SELECT id, user_id, email FROM account_token
            WHERE token_hash = ? AND purpose = ? AND used_at IS NULL AND expires_at > now()
            """, (rs, i) -> new Token(rs.getLong(1), rs.getLong(2), rs.getString(3)),
            RefreshTokenService.hash(token), purpose.name());
        return rows.stream().findFirst();
    }

    /** Uses the token up. False if another request used it first. */
    @Transactional
    public boolean consume(Token token) {
        return jdbc.update("UPDATE account_token SET used_at = now() WHERE id = ? AND used_at IS NULL AND "
            + "expires_at > now()", token.id()) == 1;
    }

    /** Cancels the user's unused tokens for a purpose (a newer link was sent, or the address changed). */
    @Transactional
    public void cancel(long userId, Purpose purpose) {
        jdbc.update("UPDATE account_token SET used_at = now() WHERE user_id = ? AND purpose = ? AND used_at IS NULL",
            userId, purpose.name());
    }

    @Scheduled(cron = "0 23 3 * * *")
    @SchedulerLock(name = "account-token-purge")
    public void purgeExpired() {
        jdbc.update("DELETE FROM account_token WHERE expires_at < now() - interval '7 days'");
    }
}
