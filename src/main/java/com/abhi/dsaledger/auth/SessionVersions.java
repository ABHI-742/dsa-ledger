package com.abhi.dsaledger.auth;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * What every authenticated request checks beyond the JWT signature and expiry: is the token's version still the
 * user's current one (a password change or "log out everywhere" raises it), and has its session been ended?
 * Both answers come from one Redis round trip (MGET of two keys).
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
 */
@Component
public class SessionVersions {

    static final Duration CACHE_TTL = Duration.ofSeconds(60);

    private static final Logger log = LoggerFactory.getLogger(SessionVersions.class);

    // KEYS[1]; ARGV version, ttl ms. Keeps the larger of the cached and given versions; returns the result.
    private static final RedisScript<Long> SET_MAX = RedisScript.of("""
        local cur = redis.call('GET', KEYS[1])
        if (not cur) or tonumber(cur) < tonumber(ARGV[1]) then
          redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
          return tonumber(ARGV[1])
        end
        return tonumber(cur)
        """, Long.class);

    /** Current version (empty if the user is gone) and whether the given session was ended. */
    public record State(OptionalInt version, boolean sessionEnded) {
    }

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final Duration accessTtl;

    public SessionVersions(StringRedisTemplate redis, JdbcTemplate jdbc, MeterRegistry meters,
                           DsaLedgerProperties props) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.meters = meters;
        this.accessTtl = props.jwt().ttl();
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
        OptionalInt version;
        if (values.get(0) != null) {
            version = OptionalInt.of(Integer.parseInt(values.get(0)));
        } else {
            version = load(userId);
            version.ifPresent(v -> publish(userId, v));
        }
        return new State(version, values.get(1) != null);
    }

    /** Called after the transaction that raised the version has committed. */
    public void publish(long userId, int version) {
        try {
            redis.execute(SET_MAX, List.of(versionKey(userId)), String.valueOf(version),
                String.valueOf(CACHE_TTL.toMillis()));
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

    private OptionalInt load(long userId) {
        List<Integer> v = jdbc.queryForList("SELECT token_version FROM app_user WHERE id = ?", Integer.class, userId);
        return v.isEmpty() ? OptionalInt.empty() : OptionalInt.of(v.get(0));
    }

    /** Ended means no unrevoked token is left in the family. */
    private boolean endedInDb(UUID session) {
        Boolean live = jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM refresh_token WHERE family_id = ? AND revoked_at IS NULL)",
            Boolean.class, session);
        return !Boolean.TRUE.equals(live);
    }

    private static String versionKey(long userId) {
        return "dsaledger:tv:" + userId;
    }

    private static String endedKey(UUID session) {
        return "dsaledger:session-ended:" + session;
    }
}
