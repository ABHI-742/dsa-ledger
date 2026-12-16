package com.abhi.dsaledger.jobs;

import org.jspecify.annotations.Nullable;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The job table's operations. Every state change is one SQL statement, so it is atomic without an
 * explicit transaction, and {@link #enqueue} joins the caller's transaction when there is one (a lecture
 * and its indexing job are created together or not at all).
 */
@Repository
public class JobQueue {

    private static final String COLUMNS = """
        id, type, payload, status, attempts, max_attempts, run_at, last_error, result, owner_id, created_at, finished_at""";

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public JobQueue(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * Adds a job. With a dedupe key, at most one job per key can be QUEUED or RUNNING: a second enqueue
     * returns the pending job's id instead of adding another.
     */
    public long enqueue(String type, Object payload, @Nullable Long ownerId, @Nullable String dedupeKey,
                        int maxAttempts) {
        String body = write(payload);
        List<Long> inserted = jdbc.sql("""
            INSERT INTO job (type, payload, owner_id, dedupe_key, max_attempts)
            VALUES (?, ?::jsonb, ?, ?, ?)
            ON CONFLICT (dedupe_key) WHERE status IN ('QUEUED', 'RUNNING') DO NOTHING
            RETURNING id
            """).param(type).param(body).param(ownerId).param(dedupeKey).param(maxAttempts).query(Long.class).list();
        if (!inserted.isEmpty()) {
            return inserted.get(0);
        }
        return jdbc.sql("SELECT id FROM job WHERE dedupe_key = ? AND status IN ('QUEUED', 'RUNNING')").param(dedupeKey)
            .query(Long.class).single();
    }

    /**
     * Claims up to {@code limit} ready jobs for {@code worker}. SKIP LOCKED lets any number of workers on
     * any number of instances poll at once: each row is locked by the first claimer and invisible to the rest,
     * with no blocking and no double execution. The attempt counter goes up at claim time, so a job whose
     * worker dies mid-run still uses up an attempt.
     */
    public List<Job> claim(String worker, int limit, Duration lease) {
        return jdbc.sql("""
            UPDATE job SET status = 'RUNNING', locked_by = ?, locked_until = now() + make_interval(secs => ?),
                           attempts = attempts + 1, updated_at = now()
            WHERE id IN (SELECT id FROM job WHERE status = 'QUEUED' AND run_at <= now()
                         ORDER BY run_at, id FOR UPDATE SKIP LOCKED LIMIT ?)
            RETURNING %s
            """.formatted(COLUMNS)).param(worker).param((double) lease.toSeconds()).param(limit).query(this::row).list();
    }

    /** Claims one particular job if it is queued and due (tests, and an admin "run now"). */
    public Optional<Job> claimOne(String worker, long id, Duration lease) {
        return jdbc.sql("""
            UPDATE job SET status = 'RUNNING', locked_by = ?, locked_until = now() + make_interval(secs => ?),
                           attempts = attempts + 1, updated_at = now()
            WHERE id = (SELECT id FROM job WHERE id = ? AND status = 'QUEUED' AND run_at <= now()
                        FOR UPDATE SKIP LOCKED)
            RETURNING %s
            """.formatted(COLUMNS)).param(worker).param((double) lease.toSeconds()).param(id).query(this::row).list().stream().findFirst();
    }

    /** Only the current lease holder can finish a job; a worker whose lease expired gets false. */
    public boolean complete(long id, String worker, Object result) {
        return jdbc.sql("""
            UPDATE job SET status = 'DONE', result = ?::jsonb, locked_by = NULL, locked_until = NULL,
                           last_error = NULL, finished_at = now(), updated_at = now()
            WHERE id = ? AND status = 'RUNNING' AND locked_by = ?
            """).param(result == null ? null : write(result)).param(id).param(worker).update() == 1;
    }

    public boolean retryLater(long id, String worker, String error, Duration delay) {
        return jdbc.sql("""
            UPDATE job SET status = 'QUEUED', run_at = now() + make_interval(secs => ?), last_error = ?,
                           locked_by = NULL, locked_until = NULL, updated_at = now()
            WHERE id = ? AND status = 'RUNNING' AND locked_by = ?
            """).param(delay.toMillis() / 1000.0).param(truncate(error)).param(id).param(worker).update() == 1;
    }

    public boolean bury(long id, String worker, String error) {
        return jdbc.sql("""
            UPDATE job SET status = 'DEAD', last_error = ?, locked_by = NULL, locked_until = NULL,
                           finished_at = now(), updated_at = now()
            WHERE id = ? AND status = 'RUNNING' AND locked_by = ?
            """).param(truncate(error)).param(id).param(worker).update() == 1;
    }

    /**
     * Returns jobs whose worker vanished (crash, kill -9, network partition) to the queue once the lease
     * runs out, or buries them if that was their last attempt. Returns the jobs that were buried, so their
     * handlers can record the failure.
     */
    public List<Job> reapExpiredLeases() {
        jdbc.sql("""
            UPDATE job SET status = 'QUEUED', locked_by = NULL, locked_until = NULL,
                           last_error = 'lease expired (worker stopped)', updated_at = now()
            WHERE status = 'RUNNING' AND locked_until < now() AND attempts < max_attempts
            """).update();
        return jdbc.sql("""
            UPDATE job SET status = 'DEAD', locked_by = NULL, locked_until = NULL,
                           last_error = 'lease expired on the last attempt', finished_at = now(), updated_at = now()
            WHERE status = 'RUNNING' AND locked_until < now() AND attempts >= max_attempts
            RETURNING %s
            """.formatted(COLUMNS)).query(this::row).list();
    }

    /**
     * Pushes back the lease of every job this worker is running. Called periodically, so a long job (indexing a
     * large transcript) keeps its lease while its worker is alive and is retried elsewhere only if the worker dies.
     */
    public int extendLeases(String worker, Duration lease) {
        return jdbc.sql("""
            UPDATE job SET locked_until = now() + make_interval(secs => ?), updated_at = now()
            WHERE status = 'RUNNING' AND locked_by = ?
            """).param((double) lease.toSeconds()).param(worker).update();
    }

    /**
     * At shutdown: returns this worker's unfinished jobs to the queue at once, without using up the attempt, rather
     * than leaving them until their lease expires. A job that still finishes afterwards loses its lease (handlers
     * are idempotent).
     */
    public int release(String worker) {
        return jdbc.sql("""
            UPDATE job SET status = 'QUEUED', locked_by = NULL, locked_until = NULL, run_at = now(),
                           attempts = greatest(attempts - 1, 0), last_error = 'released at shutdown', updated_at = now()
            WHERE status = 'RUNNING' AND locked_by = ?
            """).param(worker).update();
    }

    /** Counts of the states worth watching. Only these, so the partial indexes answer it without a table scan. */
    public Map<String, Long> liveCounts() {
        return jdbc.sql("""
            SELECT count(*) FILTER (WHERE status = 'QUEUED'), count(*) FILTER (WHERE status = 'RUNNING'),
                   count(*) FILTER (WHERE status = 'DEAD')
            FROM job WHERE status IN ('QUEUED', 'RUNNING', 'DEAD')
            """).query((rs, i) -> Map.of("QUEUED", rs.getLong(1), "RUNNING", rs.getLong(2), "DEAD", rs.getLong(3))).single();
    }

    /** Admin: put a dead job back in the queue with a fresh set of attempts. */
    public boolean requeue(long id) {
        return jdbc.sql("""
            UPDATE job SET status = 'QUEUED', attempts = 0, run_at = now(), last_error = NULL, finished_at = NULL,
                           updated_at = now()
            WHERE id = ? AND status = 'DEAD'
            """).param(id).update() == 1;
    }

    public Optional<Job> find(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM job WHERE id = ?").param(id).query(this::row).list().stream().findFirst();
    }

    public List<Job> list(@Nullable String status, int limit) {
        return list(status, null, limit);
    }

    /** Newest first; {@code before} is the id of the last job of the previous page. */
    public List<Job> list(@Nullable String status, @Nullable Long before, int limit) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM job WHERE status = ? AND (?::bigint IS NULL OR id < ?) "
            + "ORDER BY id DESC LIMIT ?").param(status).param(before).param(before).param(limit).query(this::row).list();
    }

    public Map<String, Long> countsByStatus() {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String s : List.of("QUEUED", "RUNNING", "DONE", "DEAD")) {
            counts.put(s, 0L);
        }
        jdbc.sql("SELECT status, count(*) FROM job GROUP BY status").query(rs -> {
            counts.put(rs.getString(1), rs.getLong(2));
        });
        return counts;
    }

    public int purgeFinished(Duration doneOlderThan, Duration deadOlderThan) {
        return jdbc.sql("""
            DELETE FROM job WHERE (status = 'DONE' AND finished_at < now() - make_interval(secs => ?))
                               OR (status = 'DEAD' AND finished_at < now() - make_interval(secs => ?))
            """).param((double) doneOlderThan.toSeconds()).param((double) deadOlderThan.toSeconds()).update();
    }

    private Job row(ResultSet rs, int i) throws SQLException {
        Timestamp finished = rs.getTimestamp("finished_at");
        Long owner = rs.getObject("owner_id", Long.class);
        return new Job(rs.getLong("id"), rs.getString("type"),
            java.util.Objects.requireNonNull(read(rs.getString("payload"))), rs.getString("status"),
            rs.getInt("attempts"), rs.getInt("max_attempts"), rs.getTimestamp("run_at").toInstant(),
            rs.getString("last_error"), read(rs.getString("result")), owner,
            rs.getTimestamp("created_at").toInstant(), finished == null ? null : finished.toInstant());
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("job payload is not serialisable", e);
        }
    }

    private @Nullable JsonNode read(@Nullable String text) {
        try {
            return text == null ? null : json.readTree(text);
        } catch (JacksonException e) {
            throw new IllegalStateException("bad JSON in job table", e);
        }
    }

    private static @Nullable String truncate(@Nullable String s) {
        return s == null ? null : s.substring(0, Math.min(s.length(), 500));
    }
}
