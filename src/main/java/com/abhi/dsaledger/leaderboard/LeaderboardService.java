package com.abhi.dsaledger.leaderboard;

import org.jspecify.annotations.Nullable;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Leaderboard reads. Score = Easy 1, Medium 3, Hard 5 per solve; equal points share a rank (1, 2, 2, 4) and
 * are listed by who reached the score first.
 *
 * <ul>
 *   <li>Global top N and "my rank" come from the Redis sorted set: O(log n + N) and O(log n).</li>
 *   <li>If Redis fails, both fall back to user_score in Postgres (an index scan for top N; a count over
 *       the score index for a rank). Responses say which source served them.</li>
 *   <li>Cohort boards are bounded by cohort size and always come from Postgres.</li>
 * </ul>
 */
@Service
public class LeaderboardService {

    public record Entry(int rank, String username, int score, int easy, int medium, int hard, Instant lastSolvedAt) {
    }

    public record Board(String source, List<Entry> entries) {
    }

    public record MyRank(String source, @Nullable Integer rank, int score, long ranked) {
    }

    private static final Logger log = LoggerFactory.getLogger(LeaderboardService.class);

    private static final String ROW = """
        SELECT u.id, u.username, s.score, s.easy, s.medium, s.hard, s.last_solved_at
        FROM user_score s JOIN app_user u ON u.id = s.user_id
        """;
    private static final String ORDER = " ORDER BY s.score DESC, s.last_solved_at ASC, s.user_id ASC";

    private final JdbcClient jdbc;
    private final StringRedisTemplate redis;
    private final MeterRegistry meters;

    public LeaderboardService(JdbcClient jdbc, StringRedisTemplate redis, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.meters = meters;
    }

    public Board global(int limit) {
        try {
            Set<TypedTuple<String>> top = redis.opsForZSet().reverseRangeWithScores(LeaderboardIndex.KEY, 0, limit - 1);
            if (top == null) {
                throw new IllegalStateException("null reply");
            }
            if (top.isEmpty() && Boolean.TRUE.equals(jdbc.sql("SELECT EXISTS (SELECT 1 FROM user_score)")
                .query(Boolean.class).single())) {
                // The index is gone (Redis restarted without persistence) but scores exist: answer from Postgres
                // until the reconciler rebuilds it, rather than showing an empty board.
                throw new IllegalStateException("index empty");
            }
            List<Long> ids = top.stream().map(t -> Long.parseLong(t.getValue())).toList();
            Map<Long, Entry> rows = rowsFor(ids);
            List<Entry> ordered = new ArrayList<>(ids.size());
            for (Long id : ids) {
                Entry e = rows.get(id);
                if (e != null) { // user deleted since the index was written
                    ordered.add(e);
                }
            }
            return new Board("redis", rank(ordered));
        } catch (RuntimeException e) {
            fallback("global", e);
            return new Board("postgres",
                rank(jdbc.sql(ROW + ORDER + " LIMIT ?").param(limit).query(LeaderboardService::entry).list()));
        }
    }

    public MyRank myRank(long userId) {
        Integer score = jdbc.sql("SELECT score FROM user_score WHERE user_id = ?").param(userId)
            .query((rs, i) -> rs.getInt(1)).list()
            .stream().findFirst().orElse(null);
        try {
            Long total = redis.opsForZSet().zCard(LeaderboardIndex.KEY);
            if (score == null) {
                return new MyRank("redis", null, 0, total == null ? 0 : total);
            }
            // Everyone with more points is ahead; equal points share the rank.
            Long ahead = redis.opsForZSet().count(LeaderboardIndex.KEY, (score + 1) * LeaderboardIndex.BUCKET,
                Double.POSITIVE_INFINITY);
            return new MyRank("redis", (int) (ahead == null ? 0 : ahead) + 1, score, total == null ? 0 : total);
        } catch (RuntimeException e) {
            fallback("rank", e);
            long total = count("SELECT count(*) FROM user_score");
            if (score == null) {
                return new MyRank("postgres", null, 0, total);
            }
            long ahead = count("SELECT count(*) FROM user_score WHERE score > ?", score);
            return new MyRank("postgres", (int) ahead + 1, score, total);
        }
    }

    public List<Entry> cohort(long cohortId, int limit) {
        return rank(jdbc.sql(ROW + " JOIN cohort_member cm ON cm.user_id = s.user_id AND cm.cohort_id = ?" + ORDER
            + " LIMIT ?").param(cohortId).param(limit).query(LeaderboardService::entry).list());
    }

    private Map<Long, Entry> rowsFor(List<Long> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        Map<Long, Entry> out = new HashMap<>();
        String in = String.join(",", Collections.nCopies(ids.size(), "?"));
        jdbc.sql(ROW + " WHERE s.user_id IN (" + in + ")").params(ids).query(rs -> {
            out.put(rs.getLong(1), entry(rs, 0));
        });
        return out;
    }

    private static Entry entry(ResultSet rs, int i) throws SQLException {
        return new Entry(0, rs.getString(2), rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6),
            rs.getTimestamp(7).toInstant());
    }

    /** Standard competition ranking over an already ordered list: 1, 2, 2, 4. */
    static List<Entry> rank(List<Entry> ordered) {
        List<Entry> ranked = new ArrayList<>(ordered.size());
        for (int i = 0; i < ordered.size(); i++) {
            Entry e = ordered.get(i);
            int rank = i > 0 && ordered.get(i - 1).score() == e.score() ? ranked.get(i - 1).rank() : i + 1;
            ranked.add(new Entry(rank, e.username(), e.score(), e.easy(), e.medium(), e.hard(), e.lastSolvedAt()));
        }
        return List.copyOf(ranked);
    }

    private long count(String sql, Object... args) {
        return jdbc.sql(sql).params(args).query(Long.class).single(); // count(*) is never NULL
    }

    private void fallback(String op, RuntimeException e) {
        meters.counter("dsaledger.leaderboard.redis_fallbacks", "op", op).increment();
        log.warn("Leaderboard {} served from Postgres, Redis failed: {}", op, e.getMessage());
    }
}
