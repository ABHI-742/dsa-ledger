package com.abhi.dsaledger.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Per-account backoff after repeated wrong passwords. The per-IP rate limit stops one client from guessing fast;
 * this stops many clients (a botnet, rotating proxies) from guessing one account's password between them.
 *
 * <p>The first {@code maxFailures} wrong passwords in a row cost nothing. Each further one locks the account name
 * for {@code lockBase}, doubling every time ({@code 30 s, 1 min, 2 min, ...}) up to {@code lockMax}. While locked,
 * login answers 429 with {@code Retry-After} without checking the password at all, so guesses made during the
 * lock tell the attacker nothing. A successful login clears the count.
 *
 * <p>Two choices keep this from becoming a tool against users:
 * <ul>
 *   <li>it is a backoff, never a permanent lock, so an attacker can delay a victim's login but not disable the
 *       account, and nobody needs an admin to unlock it;</li>
 *   <li>names are tracked whether or not the account exists, so being locked out does not reveal that an
 *       account exists.</li>
 * </ul>
 * State is in Redis (atomic Lua, shared by all replicas, expiring on its own). If Redis is down it falls back to
 * an in-memory copy per instance, like the rate limiter: the protection weakens by the replica count but stays on.
 */
@Component
public class LoginThrottle {

    private static final Logger log = LoggerFactory.getLogger(LoginThrottle.class);

    // KEYS[1] failure counter, KEYS[2] lock. ARGV window ms, free failures, lock base ms, lock max ms.
    // Returns the lock just set in ms (0 when still within the free failures).
    private static final RedisScript<Long> RECORD_FAILURE = RedisScript.of("""
        local n = redis.call('INCR', KEYS[1])
        local free = tonumber(ARGV[2])
        local lock = 0
        if n > free then
          lock = math.min(tonumber(ARGV[4]), tonumber(ARGV[3]) * 2 ^ (n - free - 1))
          redis.call('SET', KEYS[2], '1', 'PX', lock)
        end
        redis.call('PEXPIRE', KEYS[1], math.max(tonumber(ARGV[1]), lock * 2))
        return lock
        """, Long.class);

    private record Local(int failures, long lockedUntil, long forgetAt) {
    }

    private final StringRedisTemplate redis;
    private final MeterRegistry meters;
    private final DsaLedgerProperties.LoginProtection config;
    private final Map<String, Local> local = new ConcurrentHashMap<>();

    public LoginThrottle(StringRedisTemplate redis, MeterRegistry meters, DsaLedgerProperties props) {
        this.redis = redis;
        this.meters = meters;
        this.config = props.loginProtection();
    }

    /** Milliseconds this account name is still locked for; 0 when a login may be tried. */
    public long lockedForMillis(String username) {
        if (!config.enabled()) {
            return 0;
        }
        String key = key(username);
        try {
            Long ttl = redis.getExpire(key + ":lock", java.util.concurrent.TimeUnit.MILLISECONDS);
            return ttl == null || ttl < 0 ? 0 : ttl;
        } catch (RuntimeException e) {
            fallback(e);
            Local l = local.get(key);
            return l == null ? 0 : Math.max(0, l.lockedUntil() - System.currentTimeMillis());
        }
    }

    /** Counts a wrong password; returns the lock it caused in ms (0 if none yet). */
    public long recordFailure(String username) {
        if (!config.enabled()) {
            return 0;
        }
        meters.counter("dsaledger.auth.login_failures").increment();
        String key = key(username);
        long lock;
        try {
            Long r = redis.execute(RECORD_FAILURE, List.of(key + ":fails", key + ":lock"),
                String.valueOf(config.failureWindow().toMillis()), String.valueOf(config.maxFailures()),
                String.valueOf(config.lockBase().toMillis()), String.valueOf(config.lockMax().toMillis()));
            lock = r == null ? 0 : r;
        } catch (RuntimeException e) {
            fallback(e);
            lock = recordLocally(key);
        }
        if (lock > 0) {
            meters.counter("dsaledger.auth.lockouts").increment();
            log.info("Login for account key {} locked for {} after repeated failures", key, Duration.ofMillis(lock));
        }
        return lock;
    }

    /** After a successful login or a password change. */
    public void reset(String username) {
        String key = key(username);
        local.remove(key);
        try {
            redis.delete(List.of(key + ":fails", key + ":lock"));
        } catch (RuntimeException e) {
            fallback(e);
        }
    }

    private long recordLocally(String key) {
        long now = System.currentTimeMillis();
        Local next = local.compute(key, (k, l) -> {
            int n = (l == null || l.forgetAt() < now ? 0 : l.failures()) + 1;
            long lock = n > config.maxFailures()
                ? Math.min(config.lockMax().toMillis(), config.lockBase().toMillis() << Math.min(30, n - config.maxFailures() - 1))
                : 0;
            return new Local(n, lock > 0 ? now + lock : 0, now + Math.max(config.failureWindow().toMillis(), lock * 2));
        });
        if (local.size() > 100_000) {
            local.values().removeIf(l -> l.forgetAt() < now);
        }
        return next.lockedUntil() == 0 ? 0 : next.lockedUntil() - now;
    }

    private void fallback(RuntimeException e) {
        meters.counter("dsaledger.auth.throttle_redis_fallbacks").increment();
        log.debug("Login throttle falling back to memory: {}", e.getMessage());
    }

    /** Case-insensitive like usernames; hashed so the key is short and the name is not stored in Redis. */
    static String key(String username) {
        String normalized = username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.UTF_8));
            return "dsaledger:login:" + HexFormat.of().formatHex(digest, 0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
