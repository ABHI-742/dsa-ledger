package com.abhi.dsaledger.leaderboard;

import java.util.Arrays;
import java.util.stream.Collectors;

import com.abhi.dsaledger.problem.Problem;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Keeps user_score in step with solved_problem. Every write path that changes a user's solves calls
 * {@link #recompute} inside its own transaction; the row is rebuilt from that user's solves (one indexed
 * aggregate over a few hundred rows at most) rather than incremented, so it cannot drift. After the
 * transaction commits, the Redis mirror is updated; if that fails, the periodic reconcile repairs it.
 */
@Service
public class ScoreService {

    static final String POINTS = Arrays.stream(Problem.Difficulty.values())
        .map(d -> "WHEN '" + d.name() + "' THEN " + d.points)
        .collect(Collectors.joining(" ", "CASE p.difficulty ", " END"));

    private static final String AGGREGATE = """
        SELECT s.user_id, sum(%s) AS score,
               count(*) FILTER (WHERE p.difficulty = 'EASY'),
               count(*) FILTER (WHERE p.difficulty = 'MEDIUM'),
               count(*) FILTER (WHERE p.difficulty = 'HARD'),
               max(s.solved_at)
        FROM solved_problem s JOIN problem p ON p.id = s.problem_id
        %s
        GROUP BY s.user_id
        """;

    private static final String UPSERT = """
        INSERT INTO user_score (user_id, score, easy, medium, hard, last_solved_at)
        %s
        ON CONFLICT (user_id) DO UPDATE SET score = EXCLUDED.score, easy = EXCLUDED.easy,
            medium = EXCLUDED.medium, hard = EXCLUDED.hard, last_solved_at = EXCLUDED.last_solved_at,
            updated_at = now()
        WHERE (user_score.score, user_score.easy, user_score.medium, user_score.hard, user_score.last_solved_at)
              IS DISTINCT FROM (EXCLUDED.score, EXCLUDED.easy, EXCLUDED.medium, EXCLUDED.hard, EXCLUDED.last_solved_at)
        """;

    /*
     * Transaction-scoped advisory locks. The aggregate reads the snapshot taken when its statement starts, so two
     * transactions adding solves for one user at once could each write a total that misses the other's solve.
     * Taking the user's lock in a statement of its own makes the second aggregate start after the first commits.
     * Per-user recomputes share the ALL_USERS lock; a full recompute takes it exclusively.
     */
    private static final int USER_LOCKS = 4201;
    private static final int GLOBAL_LOCKS = 4200;
    private static final int ALL_USERS = 0;

    private final JdbcClient jdbc;
    private final LeaderboardIndex index;

    public ScoreService(JdbcClient jdbc, LeaderboardIndex index) {
        this.jdbc = jdbc;
        this.index = index;
    }

    /** Must run inside the transaction that changed the user's solves. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recompute(long userId) {
        jdbc.sql("SELECT pg_advisory_xact_lock_shared(?, ?)").param(GLOBAL_LOCKS).param(ALL_USERS).query(rs -> { });
        jdbc.sql("SELECT pg_advisory_xact_lock(?, ?)").param(USER_LOCKS).param((int) (userId % Integer.MAX_VALUE))
            .query(rs -> { });
        jdbc.sql(UPSERT.formatted(AGGREGATE.formatted(POINTS, "WHERE s.user_id = ?"))).param(userId).update();
        // Zero rows above means either no solves left or nothing changed; only the first removes the score.
        jdbc.sql("DELETE FROM user_score WHERE user_id = ? AND NOT EXISTS (SELECT 1 FROM solved_problem WHERE user_id = ?)")
            .param(userId).param(userId).update();
        afterCommit(() -> index.refreshUser(userId));
    }

    /** For catalog changes (difficulty edits, deleted problems) that move many users' scores at once. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recomputeAll() {
        jdbc.sql("SELECT pg_advisory_xact_lock(?, ?)").param(GLOBAL_LOCKS).param(ALL_USERS).query(rs -> { });
        jdbc.sql(UPSERT.formatted(AGGREGATE.formatted(POINTS, ""))).update();
        jdbc.sql("DELETE FROM user_score u WHERE NOT EXISTS (SELECT 1 FROM solved_problem s WHERE s.user_id = u.user_id)").update();
        afterCommit(index::rebuild);
    }

    private static void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
