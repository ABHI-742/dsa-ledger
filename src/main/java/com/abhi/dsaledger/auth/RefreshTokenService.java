package com.abhi.dsaledger.auth;

import org.jspecify.annotations.Nullable;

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
import com.abhi.dsaledger.notify.SecurityAlerts;
import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.config.SessionProperties;
import com.abhi.dsaledger.web.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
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
 * <p>A session has two limits: a token unused for {@code refresh-ttl} (14 days) expires, and the whole family
 * ends {@code session.max-age} (30 days) after login however often it is refreshed. Every token row carries
 * that end ({@code session_expires_at}), copied unchanged on rotation, and no token outlives it.
 *
 * <p>Ending a session revokes its family and also marks the session ended in {@link SessionVersions}, so the
 * access token already handed out for it stops working at once instead of at expiry.
 */
@Service
public class RefreshTokenService {

    /** {@code expiresAt}: when this refresh token stops working if unused (never after the session's end). */
    public record Issued(@Nullable String token, long userId, UUID familyId, @Nullable Instant expiresAt) {
    }

    /**
     * One active session: when it started, when its token was last refreshed, from where, and when it ends
     * at the latest ({@code expiresAt}, the absolute limit).
     */
    public record Session(UUID id, Instant startedAt, @Nullable Instant lastUsedAt, @Nullable String ip,
                          @Nullable String userAgent, @Nullable Instant expiresAt) {
    }

    private record Row(long id, long userId, UUID familyId, Instant expiresAt, @Nullable Instant usedAt,
                       @Nullable Instant revokedAt, Instant sessionExpiresAt) {
    }

    private static final Logger log = LoggerFactory.getLogger(RefreshTokenService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient jdbc;
    private final MeterRegistry meters;
    private final SessionVersions sessions;
    private final SecurityAudit audit;
    private final SecurityAlerts alerts;
    private final Duration ttl;
    private final Duration sessionMaxAge;

    public RefreshTokenService(JdbcClient jdbc, MeterRegistry meters, SessionVersions sessions, SecurityAudit audit,
                               SecurityAlerts alerts, DsaLedgerProperties props, SessionProperties sessionProps) {
        this.alerts = alerts;
        this.jdbc = jdbc;
        this.meters = meters;
        this.sessions = sessions;
        this.audit = audit;
        this.ttl = props.jwt().refreshTtl();
        this.sessionMaxAge = sessionProps.maxAge();
    }

    /** Starts a new family (a login or registration). */
    @Transactional
    public Issued issue(long userId, ClientInfo client) {
        return insert(userId, UUID.randomUUID(), client, Instant.now().plus(sessionMaxAge));
    }

    /**
     * Exchanges a refresh token for the next one in its family. The row is locked (FOR UPDATE), so two
     * concurrent refreshes with the same token cannot both succeed: the second sees it used and revokes.
     */
    @Transactional(noRollbackFor = ApiException.class)
    public Issued rotate(String token, ClientInfo client) {
        List<Row> rows = jdbc.sql("""
            SELECT id, user_id, family_id, expires_at, used_at, revoked_at, session_expires_at FROM refresh_token
            WHERE token_hash = ? FOR UPDATE
            """).param(hash(token)).query((rs, i) -> new Row(rs.getLong(1), rs.getLong(2), rs.getObject(3, UUID.class),
            rs.getTimestamp(4).toInstant(), instant(rs.getTimestamp(5)), instant(rs.getTimestamp(6)),
            rs.getTimestamp(7).toInstant())).list();
        if (rows.isEmpty()) {
            throw invalid();
        }
        Row row = rows.get(0);
        Instant now = Instant.now();
        if (row.revokedAt() != null || row.expiresAt().isBefore(now)) {
            throw invalid();
        }
        if (!row.sessionExpiresAt().isAfter(now)) {
            // The absolute limit passed (normally expires_at catches it first). End the family for the list.
            revokeFamily(row.familyId());
            throw invalid();
        }
        if (row.usedAt() != null) {
            int n = revokeFamily(row.familyId());
            meters.counter("dsaledger.auth.refresh_reuse").increment();
            log.warn("Refresh token reuse for user {}: revoked {} tokens in family {}", row.userId(), n, row.familyId());
            audit.record(SecurityEventType.REFRESH_TOKEN_REUSE, row.userId(), null,
                Map.of("session", row.familyId().toString(), "revokedTokens", n));
            alerts.sessionReused(row.userId(), row.familyId(), n);
            throw invalid();
        }
        jdbc.sql("UPDATE refresh_token SET used_at = now() WHERE id = ?").param(row.id()).update();
        return insert(row.userId(), row.familyId(), client, row.sessionExpiresAt());
    }

    /** Logout: ends the session the token belongs to. Returns its user and family; empty for unknown tokens. */
    @Transactional
    public Optional<Issued> revoke(String token) {
        List<Issued> found = jdbc.sql("SELECT user_id, family_id FROM refresh_token WHERE token_hash = ?")
            .param(hash(token))
            .query((rs, i) -> new Issued(null, rs.getLong(1), rs.getObject(2, UUID.class), null)).list();
        found.forEach(f -> revokeFamily(f.familyId()));
        return found.stream().findFirst();
    }

    /** Active sessions of a user, most recently used first. */
    public List<Session> sessions(long userId) {
        return jdbc.sql("""
            SELECT family_id, min(created_at), max(created_at),
                   (array_agg(ip ORDER BY id DESC))[1], (array_agg(user_agent ORDER BY id DESC))[1],
                   min(session_expires_at)
            FROM refresh_token WHERE user_id = ?
            GROUP BY family_id
            HAVING bool_and(revoked_at IS NULL) AND max(expires_at) > now() AND min(session_expires_at) > now()
            ORDER BY max(created_at) DESC
            """).param(userId).query((rs, i) -> new Session(rs.getObject(1, UUID.class), rs.getTimestamp(2).toInstant(),
            rs.getTimestamp(3).toInstant(), rs.getString(4), rs.getString(5), rs.getTimestamp(6).toInstant())).list();
    }

    /** Ends one session of this user. False if there is no such session for them. */
    @Transactional
    public boolean revokeSession(long userId, UUID family) {
        int n = jdbc.sql("UPDATE refresh_token SET revoked_at = now() WHERE user_id = ? AND family_id = ? "
            + "AND revoked_at IS NULL").param(userId).param(family).update();
        if (n > 0) {
            sessions.markSessionEnded(family);
        }
        return n > 0;
    }

    /** Ends every session of the user except {@code keep} (may be null). Returns how many sessions ended. */
    @Transactional
    public int revokeAllExcept(long userId, @Nullable UUID keep) {
        List<UUID> families = jdbc.sql("""
            UPDATE refresh_token SET revoked_at = now()
            WHERE user_id = ? AND revoked_at IS NULL AND (?::uuid IS NULL OR family_id <> ?::uuid)
            RETURNING family_id
            """).param(userId).param(keep).param(keep).query(UUID.class).list();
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
        int n = jdbc.sql("DELETE FROM refresh_token WHERE expires_at < now() - interval '1 day'").update();
        log.info("Purged {} expired refresh tokens", n);
    }

    private int revokeFamily(UUID family) {
        int n = jdbc.sql("UPDATE refresh_token SET revoked_at = now() WHERE family_id = ? AND revoked_at IS NULL")
            .param(family).update();
        sessions.markSessionEnded(family);
        return n;
    }

    private Issued insert(long userId, UUID family, ClientInfo client, Instant sessionExpiresAt) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant idle = Instant.now().plus(ttl);
        Instant expires = idle.isBefore(sessionExpiresAt) ? idle : sessionExpiresAt;
        jdbc.sql("""
            INSERT INTO refresh_token (user_id, family_id, token_hash, expires_at, session_expires_at, ip, user_agent)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """).param(userId).param(family).param(hash(token)).param(Timestamp.from(expires)).param(Timestamp.from(sessionExpiresAt)).param(client.ip()).param(client.userAgent()).update();
        return new Issued(token, userId, family, expires);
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

    private static @Nullable Instant instant(@Nullable Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
