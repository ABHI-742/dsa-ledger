package com.abhi.dsaledger.leaderboard;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Redis sorted-set mirror of user_score. Member = user id, score = points * 1e10 + (1e10 - 1 - epoch
 * seconds of the last solve), so a higher sort score means more points, and among equal points the
 * learner who got there first. Both parts fit exactly in a double (points up to ~900,000).
 *
 * <p>Postgres is the source of truth. Writes here are best effort: a failure is logged and counted, and
 * {@link #rebuild} (run at startup and periodically) replaces the whole set from user_score.
 */
@Component
public class LeaderboardIndex {

    static final String KEY = "dsaledger:lb:global";
    static final double BUCKET = 1e10;

    private static final Logger log = LoggerFactory.getLogger(LeaderboardIndex.class);

    private final StringRedisTemplate redis;
    private final JdbcClient jdbc;
    private final MeterRegistry meters;

    public LeaderboardIndex(StringRedisTemplate redis, JdbcClient jdbc, MeterRegistry meters) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.meters = meters;
    }

    static double sortScore(int points, Instant lastSolved) {
        return points * BUCKET + (BUCKET - 1 - lastSolved.getEpochSecond());
    }

    /** Points encoded in a sort score. */
    static int points(double sortScore) {
        return (int) Math.floor(sortScore / BUCKET);
    }

    public void refreshUser(long userId) {
        try {
            List<double[]> row = jdbc.sql("SELECT score, extract(epoch FROM last_solved_at) FROM user_score WHERE user_id = ?")
                .param(userId).query((rs, i) -> new double[] {rs.getInt(1), rs.getDouble(2)}).list();
            if (row.isEmpty()) {
                redis.opsForZSet().remove(KEY, String.valueOf(userId));
            } else {
                redis.opsForZSet().add(KEY, String.valueOf(userId),
                    sortScore((int) row.get(0)[0], Instant.ofEpochSecond((long) row.get(0)[1])));
            }
        } catch (RuntimeException e) {
            meters.counter("dsaledger.leaderboard.index_errors", "op", "refresh").increment();
            log.warn("Leaderboard index refresh failed for user {} (reconcile will repair it): {}", userId, e.getMessage());
        }
    }

    /** Rebuilds the whole set into a temporary key and swaps it in atomically with RENAME. */
    public int rebuild() {
        try {
            String tmp = KEY + ":rebuild:" + System.nanoTime();
            Set<TypedTuple<String>> batch = new HashSet<>();
            int[] total = {0};
            jdbc.sql("SELECT user_id, score, extract(epoch FROM last_solved_at) FROM user_score").query(rs -> {
                batch.add(new DefaultTypedTuple<>(String.valueOf(rs.getLong(1)),
                    sortScore(rs.getInt(2), Instant.ofEpochSecond((long) rs.getDouble(3)))));
                total[0]++;
                if (batch.size() == 1000) {
                    redis.opsForZSet().add(tmp, batch);
                    batch.clear();
                }
            });
            if (!batch.isEmpty()) {
                redis.opsForZSet().add(tmp, batch);
            }
            if (total[0] == 0) {
                redis.delete(KEY);
            } else {
                redis.rename(tmp, KEY);
            }
            meters.counter("dsaledger.leaderboard.rebuilds").increment();
            return total[0];
        } catch (RuntimeException e) {
            meters.counter("dsaledger.leaderboard.index_errors", "op", "rebuild").increment();
            log.warn("Leaderboard index rebuild failed: {}", e.getMessage());
            return -1;
        }
    }
}
