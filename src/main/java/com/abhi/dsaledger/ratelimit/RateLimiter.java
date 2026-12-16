package com.abhi.dsaledger.ratelimit;

import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

/**
 * Rate limits shared by all instances, kept in Redis (one key per client per rule, expiring on its own).
 * The check is a Lua script, so read-decide-write is atomic in Redis, and it uses Redis's clock, so app
 * instances with skewed clocks agree. If Redis is unreachable the limiter falls back to a per-instance
 * in-memory copy of the same algorithm: limits get looser by the replica count, but never switch off.
 */
@Component
public class RateLimiter {

    public record Limit(String name, int requests, Duration period, int burst) {
        long intervalMs() {
            return Math.max(1, period.toMillis() / requests);
        }
    }

    public record Result(boolean allowed, long retryAfterMillis, String store) {
    }

    private static final Logger log = LoggerFactory.getLogger(RateLimiter.class);

    // KEYS[1] key; ARGV interval ms, burst. Returns {allowed (1/0), retry-after ms}.
    private static final RedisScript<List> GCRA = RedisScript.of("""
        local t = redis.call('TIME')
        local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
        local interval = tonumber(ARGV[1])
        local burst = tonumber(ARGV[2])
        local tat = tonumber(redis.call('GET', KEYS[1]) or now)
        if tat < now then tat = now end
        local new_tat = tat + interval
        local allow_at = new_tat - interval * burst
        if now < allow_at then
          return {0, allow_at - now}
        end
        redis.call('SET', KEYS[1], new_tat, 'PX', new_tat - now)
        return {1, 0}
        """, List.class);

    // The same test without taking a cell: would a request now be allowed? Returns {allowed (1/0), retry-after ms}.
    private static final RedisScript<List> GCRA_PEEK = RedisScript.of("""
        local t = redis.call('TIME')
        local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
        local interval = tonumber(ARGV[1])
        local burst = tonumber(ARGV[2])
        local tat = tonumber(redis.call('GET', KEYS[1]) or now)
        if tat < now then tat = now end
        local allow_at = tat + interval - interval * burst
        if now < allow_at then
          return {0, allow_at - now}
        end
        return {1, 0}
        """, List.class);

    private final StringRedisTemplate redis;
    private final MeterRegistry meters;
    private final Map<String, Long> local = new ConcurrentHashMap<>();

    public RateLimiter(StringRedisTemplate redis, MeterRegistry meters) {
        this.redis = redis;
        this.meters = meters;
    }

    public Result check(Limit limit, @Nullable String client) {
        String key = key(limit, client);
        Result result;
        try {
            List<?> r = redis.execute(GCRA, List.of(key), String.valueOf(limit.intervalMs()),
                String.valueOf(limit.burst()));
            result = new Result(((Number) r.get(0)).longValue() == 1, ((Number) r.get(1)).longValue(), "redis");
        } catch (RuntimeException e) {
            meters.counter("dsaledger.ratelimit.redis_fallbacks").increment();
            log.debug("Rate limiter falling back to memory: {}", e.getMessage());
            result = checkLocally(key, limit);
        }
        recordDecision(limit, result.allowed());
        return result;
    }

    /** Counts a decision in {@code dsaledger.ratelimit.decisions{rule, outcome}}; {@link #check} does it itself. */
    public void recordDecision(Limit limit, boolean allowed) {
        meters.counter("dsaledger.ratelimit.decisions", "rule", limit.name(),
            "outcome", allowed ? "allowed" : "limited").increment();
    }

    /**
     * Whether {@code client} is within {@code limit} right now, without using any of it. For limits that count
     * failures: the gate peeks before doing the work, and only a failure is charged with {@link #check}.
     */
    public Result peek(Limit limit, String client) {
        String key = key(limit, client);
        try {
            List<?> r = redis.execute(GCRA_PEEK, List.of(key), String.valueOf(limit.intervalMs()),
                String.valueOf(limit.burst()));
            return new Result(((Number) r.get(0)).longValue() == 1, ((Number) r.get(1)).longValue(), "redis");
        } catch (RuntimeException e) {
            meters.counter("dsaledger.ratelimit.redis_fallbacks").increment();
            Gcra.Decision d = Gcra.decide(local.get(key), System.currentTimeMillis(), limit.intervalMs(),
                limit.burst());
            return new Result(d.allowed(), d.retryAfterMillis(), "memory");
        }
    }

    private static String key(Limit limit, @Nullable String client) {
        return "dsaledger:rl:" + limit.name() + ":" + client;
    }

    private Result checkLocally(String key, Limit limit) {
        long now = System.currentTimeMillis();
        Gcra.Decision[] out = new Gcra.Decision[1];
        local.compute(key, (k, tat) -> {
            out[0] = Gcra.decide(tat, now, limit.intervalMs(), limit.burst());
            return out[0].newTat();
        });
        if (local.size() > 100_000) { // crude bound; entries whose TAT has passed carry no state
            local.values().removeIf(tat -> tat < now);
        }
        return new Result(out[0].allowed(), out[0].retryAfterMillis(), "memory");
    }
}
