package com.abhi.dsaledger.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.config.ServerKeys;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * What every authenticated request checks beyond the JWT signature and expiry: is the token's version still the
 * user's current one (a password change, role change or "log out everywhere" raises it), has its session been
 * ended, and what is the user's role right now? All three come from one Redis round trip (MGET of two keys).
 * The role used for authorization is this one, from the database, not the role written into the token.
 *
 * <ul>
 *   <li>Token versions: PostgreSQL ({@code app_user.token_version}) is the truth, Redis caches it for
 *       {@link #CACHE_TTL}. Versions only go up and every cache write keeps the larger value (a Lua
 *       compare-and-set), so a slow reader that loaded an old version cannot overwrite a newer one.</li>
 *   <li>Ended sessions: a key per ended session, kept for as long as an access token lives, after which every
 *       token of that session has expired anyway.</li>
 * </ul>
 * If Redis is down, both checks go to the database. If a write to Redis fails, an old token can be accepted for
 * at most {@link #CACHE_TTL} (version) or until it expires (ended session).
 *
 * <p>Redis is a cache, not an authority: each cached "version:role" carries an HMAC under a {@link ServerKeys} key,
 * which only the app holds. An entry someone wrote into Redis directly (to make an account ADMIN, say) fails the
 * check, is counted, and is replaced from the database.
 */
@Component
public class SessionVersions {

    static final Duration CACHE_TTL = Duration.ofSeconds(60);

    private static final Logger log = LoggerFactory.getLogger(SessionVersions.class);

    // KEYS[1]; ARGV "version:role", version, ttl ms. The cached value is "version:role"; it is replaced only by
    // a higher version (or set when absent). Returns the version now cached.
    private static final RedisScript<Long> SET_MAX = RedisScript.of("""
        local cur = redis.call('GET', KEYS[1])
        local curVersion = cur and tonumber(string.match(cur, '^(%d+)'))
        if (not curVersion) or curVersion < tonumber(ARGV[2]) then
          redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[3])
          return tonumber(ARGV[2])
        end
        return curVersion
        """, Long.class);

    /** The user's current token version and role. */
    public record UserState(int version, String role) {
    }

    /** Current user state (empty if the user is gone) and whether the given session was ended. */
    public record State(java.util.Optional<UserState> user, boolean sessionEnded) {
    }

    private final StringRedisTemplate redis;
    private final JdbcClient jdbc;
    private final MeterRegistry meters;
    private final Duration accessTtl;
    private final ServerKeys keys;

    public SessionVersions(StringRedisTemplate redis, JdbcClient jdbc, MeterRegistry meters,
                           DsaLedgerProperties props, ServerKeys keys) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.meters = meters;
        this.accessTtl = props.jwt().ttl();
        this.keys = keys;
    }

    public State check(long userId, UUID session) {
        List<String> values;
        try {
            values = session == null
                ? Arrays.asList(redis.opsForValue().get(versionKey(userId)), null)
                : redis.opsForValue().multiGet(List.of(versionKey(userId), endedKey(session)));
        } catch (RuntimeException e) {
            meters.counter("dsaledger.auth.session_version_redis_fallbacks").increment();
            log.debug("Session state cache unavailable: {}", e.getMessage());
            return new State(load(userId), session != null && endedInDb(session));
        }
        java.util.Optional<UserState> user = parse(userId, values.get(0));
        if (user.isEmpty()) {
            if (values.get(0) != null) {
                // Present but not ours (forged, or an older format): drop it so the database value replaces it.
                meters.counter("dsaledger.auth.session_cache_rejected").increment();
                deleteQuietly(versionKey(userId));
            }
            user = load(userId);
            user.ifPresent(u -> publish(userId, u));
        }
        return new State(user, values.get(1) != null);
    }

    /** Called after the transaction that raised the version has committed. */
    public void publish(long userId, UserState state) {
        try {
            String value = state.version() + ":" + state.role();
            redis.execute(SET_MAX, List.of(versionKey(userId)), value + ":" + mac(userId, value),
                String.valueOf(state.version()), String.valueOf(CACHE_TTL.toMillis()));
        } catch (RuntimeException e) {
            log.debug("Could not cache token version for user {}: {}", userId, e.getMessage());
        }
    }

    public void markSessionEnded(UUID session) {
        try {
            redis.opsForValue().set(endedKey(session), "1", accessTtl.plusSeconds(5));
        } catch (RuntimeException e) {
            log.debug("Could not mark session {} ended in Redis: {}", session, e.getMessage());
        }
    }

    /** Reads the user's state from the database (after a change, before publishing it). */
    public java.util.Optional<UserState> load(long userId) {
        return jdbc.sql("SELECT token_version, role FROM app_user WHERE id = ?").param(userId)
            .query((rs, i) -> new UserState(rs.getInt(1), rs.getString(2))).list().stream().findFirst();
    }

    /** "version:role:mac"; empty when absent, malformed or not signed by us. */
    java.util.Optional<UserState> parse(long userId, String cached) {
        if (cached == null) {
            return java.util.Optional.empty();
        }
        int last = cached.lastIndexOf(':');
        int first = cached.indexOf(':');
        if (first < 1 || last <= first) {
            return java.util.Optional.empty();
        }
        String value = cached.substring(0, last);
        if (!MessageDigest.isEqual(mac(userId, value).getBytes(StandardCharsets.US_ASCII),
                cached.substring(last + 1).getBytes(StandardCharsets.US_ASCII))) {
            return java.util.Optional.empty();
        }
        try {
            return java.util.Optional.of(new UserState(Integer.parseInt(value.substring(0, first)),
                value.substring(first + 1)));
        } catch (NumberFormatException e) {
            return java.util.Optional.empty();
        }
    }

    private String mac(long userId, String value) {
        return keys.mac("session-cache", userId + "|" + value);
    }

    private void deleteQuietly(String key) {
        try {
            redis.delete(key);
        } catch (RuntimeException e) {
            log.debug("Could not delete {}: {}", key, e.getMessage());
        }
    }


    /** Ended means no unrevoked token is left in the family. */
    private boolean endedInDb(UUID session) {
        Boolean live = jdbc.sql("SELECT EXISTS (SELECT 1 FROM refresh_token WHERE family_id = ? AND revoked_at IS NULL)")
            .param(session).query(Boolean.class).single();
        return !Boolean.TRUE.equals(live);
    }

    private static String versionKey(long userId) {
        return "dsaledger:user-state:" + userId;
    }

    private static String endedKey(UUID session) {
        return "dsaledger:session-ended:" + session;
    }
}
