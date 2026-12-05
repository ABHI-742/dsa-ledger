package com.abhi.dsaledger.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.web.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Opaque, rotating refresh tokens with reuse detection (the scheme in the OAuth 2.0 Security BCP).
 * Access tokens (JWTs) are short-lived and never stored; a refresh token is 256 random bits, stored only
 * as its SHA-256, single use, and grouped in a family per login. If a used token comes back, someone
 * holds a copy, so the whole family is revoked and both the thief and the user must log in again.
 */
@Service
public class RefreshTokenService {

    public record Issued(String token, long userId) {
    }

    private record Row(long id, long userId, UUID familyId, Instant expiresAt, Instant usedAt, Instant revokedAt) {
    }

    private static final Logger log = LoggerFactory.getLogger(RefreshTokenService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final Duration ttl;

    public RefreshTokenService(JdbcTemplate jdbc, MeterRegistry meters, DsaLedgerProperties props) {
        this.jdbc = jdbc;
        this.meters = meters;
        this.ttl = props.jwt().refreshTtl();
    }

    /** Starts a new family (a login or registration). */
    @Transactional
    public String issue(long userId) {
        return insert(userId, UUID.randomUUID());
    }

    /**
     * Exchanges a refresh token for the next one in its family. The row is locked (FOR UPDATE), so two
     * concurrent refreshes with the same token cannot both succeed: the second sees it used and revokes.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public Issued rotate(String token) {
        List<Row> rows = jdbc.query("""
            SELECT id, user_id, family_id, expires_at, used_at, revoked_at FROM refresh_token
            WHERE token_hash = ? FOR UPDATE
            """, (rs, i) -> new Row(rs.getLong(1), rs.getLong(2), rs.getObject(3, UUID.class),
            rs.getTimestamp(4).toInstant(), instant(rs.getTimestamp(5)), instant(rs.getTimestamp(6))), hash(token));
        if (rows.isEmpty()) {
            throw invalid();
        }
        Row row = rows.get(0);
        if (row.revokedAt() != null || row.expiresAt().isBefore(Instant.now())) {
            throw invalid();
        }
        if (row.usedAt() != null) {
            int n = revokeFamily(row.familyId());
            meters.counter("dsaledger.auth.refresh_reuse").increment();
            log.warn("Refresh token reuse for user {}: revoked {} tokens in family {}", row.userId(), n, row.familyId());
            throw invalid();
        }
        jdbc.update("UPDATE refresh_token SET used_at = now() WHERE id = ?", row.id());
        return new Issued(insert(row.userId(), row.familyId()), row.userId());
    }

    /** Logout: ends the session the token belongs to (its whole family). Unknown tokens are ignored. */
    @Transactional
    public void revoke(String token) {
        jdbc.query("SELECT family_id FROM refresh_token WHERE token_hash = ?",
            (rs, i) -> rs.getObject(1, UUID.class), hash(token)).forEach(this::revokeFamily);
    }

    @Scheduled(cron = "0 41 3 * * *")
    @SchedulerLock(name = "refresh-token-purge")
    public void purgeExpired() {
        int n = jdbc.update("DELETE FROM refresh_token WHERE expires_at < now() - interval '1 day'");
        log.info("Purged {} expired refresh tokens", n);
    }

    private int revokeFamily(UUID family) {
        return jdbc.update("UPDATE refresh_token SET revoked_at = now() WHERE family_id = ? AND revoked_at IS NULL",
            family);
    }

    private String insert(long userId, UUID family) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        jdbc.update("INSERT INTO refresh_token (user_id, family_id, token_hash, expires_at) VALUES (?, ?, ?, ?)",
            userId, family, hash(token), Timestamp.from(Instant.now().plus(ttl)));
        return token;
    }

    private static ApiException invalid() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "invalid or expired refresh token");
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
