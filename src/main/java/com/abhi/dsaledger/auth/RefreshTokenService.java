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
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.audit.SecurityEventType;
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
 * as its SHA-256, single use, and grouped in a family per login. A family is what the user sees as a session.
 * If a used token comes back, someone holds a copy, so the whole family is revoked and both the thief and the
 * user must log in again.
 *
 * <p>Ending a session revokes its family and also marks the session ended in {@link SessionVersions}, so the
 * access token already handed out for it stops working at once instead of at expiry.
 */
@Service
public class RefreshTokenService {

    public record Issued(String token, long userId, UUID familyId) {
    }

    /** One active session: when it started, when its token was last refreshed, and from where. */
    public record Session(UUID id, Instant startedAt, Instant lastUsedAt, String ip, String userAgent) {
    }

    private record Row(long id, long userId, UUID familyId, Instant expiresAt, Instant usedAt, Instant revokedAt) {
    }

    private static final Logger log = LoggerFactory.getLogger(RefreshTokenService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final SessionVersions sessions;
    private final SecurityAudit audit;
    private final Duration ttl;

    public RefreshTokenService(JdbcTemplate jdbc, MeterRegistry meters, SessionVersions sessions, SecurityAudit audit,
                               DsaLedgerProperties props) {
        this.jdbc = jdbc;
        this.meters = meters;
        this.sessions = sessions;
        this.audit = audit;
        this.ttl = props.jwt().refreshTtl();
    }

    /** Starts a new family (a login or registration). */
    @Transactional
    public Issued issue(long userId, ClientInfo client) {
        UUID family = UUID.randomUUID();
        return new Issued(insert(userId, family, client), userId, family);
    }

    /**
     * Exchanges a refresh token for the next one in its family. The row is locked (FOR UPDATE), so two
     * concurrent refreshes with the same token cannot both succeed: the second sees it used and revokes.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public Issued rotate(String token, ClientInfo client) {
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
            audit.record(SecurityEventType.REFRESH_TOKEN_REUSE, row.userId(), null,
                Map.of("session", row.familyId().toString(), "revokedTokens", n));
            throw invalid();
        }
        jdbc.update("UPDATE refresh_token SET used_at = now() WHERE id = ?", row.id());
        return new Issued(insert(row.userId(), row.familyId(), client), row.userId(), row.familyId());
    }

    /** Logout: ends the session the token belongs to. Returns its user and family; empty for unknown tokens. */
    @Transactional
    public Optional<Issued> revoke(String token) {
        List<Issued> found = jdbc.query("SELECT user_id, family_id FROM refresh_token WHERE token_hash = ?",
            (rs, i) -> new Issued(null, rs.getLong(1), rs.getObject(2, UUID.class)), hash(token));
        found.forEach(f -> revokeFamily(f.familyId()));
        return found.stream().findFirst();
    }

    /** Active sessions of a user, most recently used first. */
    public List<Session> sessions(long userId) {
        return jdbc.query("""
            SELECT family_id, min(created_at), max(created_at),
                   (array_agg(ip ORDER BY id DESC))[1], (array_agg(user_agent ORDER BY id DESC))[1]
            FROM refresh_token WHERE user_id = ?
            GROUP BY family_id
            HAVING bool_and(revoked_at IS NULL) AND max(expires_at) > now()
            ORDER BY max(created_at) DESC
            """, (rs, i) -> new Session(rs.getObject(1, UUID.class), rs.getTimestamp(2).toInstant(),
            rs.getTimestamp(3).toInstant(), rs.getString(4), rs.getString(5)), userId);
    }

    /** Ends one session of this user. False if there is no such session for them. */
    @Transactional
    public boolean revokeSession(long userId, UUID family) {
        int n = jdbc.update("UPDATE refresh_token SET revoked_at = now() WHERE user_id = ? AND family_id = ? "
            + "AND revoked_at IS NULL", userId, family);
        if (n > 0) {
            sessions.markSessionEnded(family);
        }
        return n > 0;
    }

    /** Ends every session of the user except {@code keep} (may be null). Returns how many sessions ended. */
    @Transactional
    public int revokeAllExcept(long userId, UUID keep) {
        List<UUID> families = jdbc.queryForList("""
            UPDATE refresh_token SET revoked_at = now()
            WHERE user_id = ? AND revoked_at IS NULL AND (?::uuid IS NULL OR family_id <> ?::uuid)
            RETURNING family_id
            """, UUID.class, userId, keep, keep);
        List<UUID> distinct = families.stream().distinct().toList();
        distinct.forEach(sessions::markSessionEnded);
        return distinct.size();
    }

    /** Ends every session of a user (password change or reset). Returns how many sessions ended. */
    @Transactional
    public int revokeAll(long userId) {
        return revokeAllExcept(userId, null);
    }

    @Scheduled(cron = "0 41 3 * * *")
    @SchedulerLock(name = "refresh-token-purge")
    public void purgeExpired() {
        int n = jdbc.update("DELETE FROM refresh_token WHERE expires_at < now() - interval '1 day'");
        log.info("Purged {} expired refresh tokens", n);
    }

    private int revokeFamily(UUID family) {
        int n = jdbc.update("UPDATE refresh_token SET revoked_at = now() WHERE family_id = ? AND revoked_at IS NULL",
            family);
        sessions.markSessionEnded(family);
        return n;
    }

    private String insert(long userId, UUID family, ClientInfo client) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        jdbc.update("""
            INSERT INTO refresh_token (user_id, family_id, token_hash, expires_at, ip, user_agent)
            VALUES (?, ?, ?, ?, ?, ?)
            """, userId, family, hash(token), Timestamp.from(Instant.now().plus(ttl)), client.ip(), client.userAgent());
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
