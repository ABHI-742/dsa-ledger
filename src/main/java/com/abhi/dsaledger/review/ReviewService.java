package com.abhi.dsaledger.review;

import org.jspecify.annotations.Nullable;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import com.abhi.dsaledger.insights.UserTimeZones;
import com.abhi.dsaledger.problem.Problem;
import com.abhi.dsaledger.problem.ProblemRepository;
import com.abhi.dsaledger.web.ApiException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Attempts, review cards and notes. Every method works on the caller's own rows only. */
@Service
public class ReviewService {

    public enum Outcome { SOLVED, PARTIAL, FAILED }

    public record Due(String slug, String title, String difficulty, LocalDate dueOn, int intervalDays,
                      BigDecimal ease, int reps, int lapses) {
    }

    public record Attempt(long id, String slug, Outcome outcome, @Nullable Integer minutes, int rating, boolean review,
                          Instant createdAt) {
    }

    /** What an attempt did: the attempt, and the card's next due date when the problem has one. */
    public record Recorded(Attempt attempt, @Nullable LocalDate nextDue, @Nullable Integer intervalDays) {
    }

    public record TopicRetention(String topic, int reviews, double retained) {
    }

    public record Summary(int dueToday, int overdue, int cards, List<TopicRetention> retentionByTopic) {
    }

    private final JdbcClient jdbc;
    private final ProblemRepository problems;
    private final UserTimeZones zones;
    private final Clock clock;
    private final com.abhi.dsaledger.progress.SolvedProblemRepository solved;
    private final com.abhi.dsaledger.leaderboard.ScoreService scores;

    public ReviewService(JdbcClient jdbc, ProblemRepository problems, UserTimeZones zones, Clock clock,
                         com.abhi.dsaledger.progress.SolvedProblemRepository solved,
                         com.abhi.dsaledger.leaderboard.ScoreService scores) {
        this.solved = solved;
        this.scores = scores;
        this.jdbc = jdbc;
        this.problems = problems;
        this.zones = zones;
        this.clock = clock;
    }

    public LocalDate today(long userId) {
        return LocalDate.now(clock.withZone(zones.of(userId)));
    }

    /**
     * Records an attempt. A problem with a card is a review: the card is rescheduled from {@code rating}
     * (a FAILED outcome counts as "again" whatever the rating). A first SOLVED attempt is also a solve, which
     * creates the card (the database does that) without counting as a review.
     */
    @Transactional
    public Recorded attempt(long userId, String slug, Outcome outcome, Integer minutes, int rating) {
        Problem p = problems.findBySlug(slug).orElseThrow(() -> ApiException.notFound("problem"));
        int effective = outcome == Outcome.FAILED ? 1 : rating;
        List<ReviewSchedule.Card> card = jdbc.sql("""
            SELECT interval_days, ease, reps, lapses FROM review_card WHERE user_id = ? AND problem_id = ? FOR UPDATE
            """).param(userId).param(p.getId()).query((rs, i) -> new ReviewSchedule.Card(rs.getInt(1), rs.getBigDecimal(2), rs.getInt(3), rs.getInt(4))).list();
        boolean review = !card.isEmpty();
        long id = jdbc.sql("""
            INSERT INTO attempt (user_id, problem_id, outcome, minutes, rating, review) VALUES (?, ?, ?, ?, ?, ?)
            RETURNING id
            """).param(userId).param(p.getId()).param(outcome.name()).param(minutes).param(effective).param(review).query(Long.class).single();
        Attempt attempt = jdbc.sql("SELECT created_at FROM attempt WHERE id = ?").param(id)
            .query((rs, i) -> new Attempt(id, slug, outcome, minutes, effective, review, rs.getTimestamp(1).toInstant())).single();
        if (review) {
            ReviewSchedule.Card next = ReviewSchedule.next(card.get(0), effective);
            LocalDate due = today(userId).plusDays(next.intervalDays());
            jdbc.sql("""
                UPDATE review_card SET due_on = ?, interval_days = ?, ease = ?, reps = ?, lapses = ?,
                                       last_reviewed_at = now()
                WHERE user_id = ? AND problem_id = ?
                """).param(Date.valueOf(due)).param(next.intervalDays()).param(next.ease()).param(next.reps()).param(next.lapses()).param(userId).param(p.getId()).update();
            return new Recorded(attempt, due, next.intervalDays());
        }
        if (outcome == Outcome.SOLVED) {
            // The first solve: recorded like POST /api/me/solved/{slug}; the trigger creates the card.
            if (solved.insertIfAbsent(userId, p.getId(), Instant.now(),
                    com.abhi.dsaledger.progress.SolvedProblem.Source.MANUAL.name()) > 0) {
                scores.recompute(userId);
            }
            return cardOf(userId, p.getId()).map(d -> new Recorded(attempt, d, 1))
                .orElse(new Recorded(attempt, null, null));
        }
        return new Recorded(attempt, null, null);
    }

    /** Cards due on or before today in the learner's time zone, the most overdue first. */
    public List<Due> due(long userId, int limit) {
        return jdbc.sql("""
            SELECT p.slug, p.title, p.difficulty, c.due_on, c.interval_days, c.ease, c.reps, c.lapses
            FROM review_card c JOIN problem p ON p.id = c.problem_id
            WHERE c.user_id = ? AND c.due_on <= ?
            ORDER BY c.due_on, c.lapses DESC, p.id LIMIT ?
            """).param(userId).param(Date.valueOf(today(userId))).param(limit).query((rs, i) -> new Due(rs.getString(1), rs.getString(2), rs.getString(3), rs.getDate(4).toLocalDate(),
                rs.getInt(5), rs.getBigDecimal(6), rs.getInt(7), rs.getInt(8))).list();
    }

    public int dueCount(long userId) {
        return jdbc.sql("SELECT count(*) FROM review_card WHERE user_id = ? AND due_on <= ?").param(userId)
            .param(Date.valueOf(today(userId))).query(Integer.class).single();
    }

    /**
     * Due and overdue counts, and per topic the share of reviews in the last 90 days that were remembered
     * (rated 2 or more), weakest first.
     */
    public Summary summary(long userId) {
        LocalDate today = today(userId);
        int[] counts = jdbc.sql("""
            SELECT count(*) FILTER (WHERE due_on <= ?), count(*) FILTER (WHERE due_on < ?), count(*)
            FROM review_card WHERE user_id = ?
            """).param(Date.valueOf(today)).param(Date.valueOf(today)).param(userId).query((rs, i) -> new int[] {rs.getInt(1), rs.getInt(2), rs.getInt(3)}).single();
        List<TopicRetention> retention = jdbc.sql("""
            SELECT t.topic, count(*), avg(CASE WHEN a.rating >= 2 THEN 1.0 ELSE 0.0 END)
            FROM attempt a JOIN problem_topic t ON t.problem_id = a.problem_id
            WHERE a.user_id = ? AND a.review AND a.created_at > now() - interval '90 days'
            GROUP BY t.topic ORDER BY 3, 2 DESC, t.topic
            """).param(userId).query((rs, i) -> new TopicRetention(rs.getString(1), rs.getInt(2), rs.getDouble(3))).list();
        return new Summary(counts[0], counts[1], counts[2], retention);
    }

    public List<Attempt> attempts(long userId, String slug, Long before, int limit) {
        return jdbc.sql("""
            SELECT a.id, p.slug, a.outcome, a.minutes, a.rating, a.review, a.created_at
            FROM attempt a JOIN problem p ON p.id = a.problem_id
            WHERE a.user_id = ? AND (?::varchar IS NULL OR p.slug = ?) AND (?::bigint IS NULL OR a.id < ?)
            ORDER BY a.id DESC LIMIT ?
            """).param(userId).param(slug).param(slug).param(before).param(before).param(limit).query((rs, i) -> new Attempt(rs.getLong(1), rs.getString(2), Outcome.valueOf(rs.getString(3)),
                (Integer) rs.getObject(4), rs.getInt(5), rs.getBoolean(6), rs.getTimestamp(7).toInstant())).list();
    }

    public Optional<String> note(long userId, String slug) {
        Problem p = problems.findBySlug(slug).orElseThrow(() -> ApiException.notFound("problem"));
        return jdbc.sql("SELECT note FROM problem_note WHERE user_id = ? AND problem_id = ?").param(userId)
            .param(p.getId()).query((rs, i) -> rs.getString(1)).list().stream().findFirst();
    }

    public void saveNote(long userId, String slug, String note) {
        Problem p = problems.findBySlug(slug).orElseThrow(() -> ApiException.notFound("problem"));
        jdbc.sql("""
            INSERT INTO problem_note (user_id, problem_id, note) VALUES (?, ?, ?)
            ON CONFLICT (user_id, problem_id) DO UPDATE SET note = EXCLUDED.note, updated_at = now()
            """).param(userId).param(p.getId()).param(note).update();
    }

    public void deleteNote(long userId, String slug) {
        Problem p = problems.findBySlug(slug).orElseThrow(() -> ApiException.notFound("problem"));
        jdbc.sql("DELETE FROM problem_note WHERE user_id = ? AND problem_id = ?").param(userId)
            .param(p.getId()).update();
    }

    private Optional<LocalDate> cardOf(long userId, long problemId) {
        return jdbc.sql("SELECT due_on FROM review_card WHERE user_id = ? AND problem_id = ?").param(userId)
            .param(problemId).query((rs, i) -> rs.getDate(1).toLocalDate()).list().stream().findFirst();
    }
}
