package com.abhi.dsaledger.leaderboard;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import com.abhi.dsaledger.problem.Problem;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Score = sum of difficulty points over solved problems (Easy 1, Medium 3, Hard 5). Ties share a rank
 * and are listed by who reached the score first. Results are cached for 30 s and evicted on any change
 * to solves or the catalog.
 */
@Service
public class LeaderboardService {

    public record Entry(int rank, String username, int score, int easy, int medium, int hard, Instant lastSolvedAt) {
    }

    private static final String POINTS = Arrays.stream(Problem.Difficulty.values())
        .map(d -> "WHEN '" + d.name() + "' THEN " + d.points)
        .collect(Collectors.joining(" ", "CASE p.difficulty ", " END"));

    private static final String SQL = """
        SELECT u.username,
               sum(%s) AS score,
               count(*) FILTER (WHERE p.difficulty = 'EASY')   AS easy,
               count(*) FILTER (WHERE p.difficulty = 'MEDIUM') AS medium,
               count(*) FILTER (WHERE p.difficulty = 'HARD')   AS hard,
               max(s.solved_at) AS last_solved
        FROM app_user u
        JOIN solved_problem s ON s.user_id = u.id
        JOIN problem p ON p.id = s.problem_id
        %s
        GROUP BY u.id, u.username
        ORDER BY score DESC, last_solved ASC, u.username
        LIMIT ?
        """;

    private final JdbcTemplate jdbc;

    public LeaderboardService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Cacheable(cacheNames = "leaderboard", key = "'global:' + #limit")
    public List<Entry> global(int limit) {
        return query(SQL.formatted(POINTS, ""), limit);
    }

    @Cacheable(cacheNames = "leaderboard", key = "'cohort:' + #cohortId + ':' + #limit")
    public List<Entry> cohort(long cohortId, int limit) {
        String join = "JOIN cohort_member cm ON cm.user_id = u.id AND cm.cohort_id = ?";
        return query(SQL.formatted(POINTS, join), cohortId, limit);
    }

    @CacheEvict(cacheNames = "leaderboard", allEntries = true)
    public void evictAll() {
    }

    private List<Entry> query(String sql, Object... args) {
        List<Entry> raw = jdbc.query(sql, (rs, i) -> new Entry(0, rs.getString("username"), rs.getInt("score"),
            rs.getInt("easy"), rs.getInt("medium"), rs.getInt("hard"),
            rs.getTimestamp("last_solved").toInstant()), args);
        // Standard competition ranking: 1, 2, 2, 4.
        List<Entry> ranked = new ArrayList<>(raw.size());
        for (int i = 0; i < raw.size(); i++) {
            Entry e = raw.get(i);
            int rank = i > 0 && raw.get(i - 1).score() == e.score() ? ranked.get(i - 1).rank() : i + 1;
            ranked.add(new Entry(rank, e.username(), e.score(), e.easy(), e.medium(), e.hard(), e.lastSolvedAt()));
        }
        return List.copyOf(ranked);
    }
}
