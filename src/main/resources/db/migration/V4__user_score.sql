-- Per-user score, maintained in the same transaction as every change to that user's solves, so the
-- leaderboard never aggregates solved_problem on a read. Redis mirrors it for O(log n) rank lookups.
CREATE TABLE user_score (
    user_id        BIGINT      PRIMARY KEY REFERENCES app_user (id) ON DELETE CASCADE,
    score          INT         NOT NULL,
    easy           INT         NOT NULL,
    medium         INT         NOT NULL,
    hard           INT         NOT NULL,
    last_solved_at TIMESTAMPTZ NOT NULL,
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_user_score_rank ON user_score (score DESC, last_solved_at ASC, user_id ASC);

INSERT INTO user_score (user_id, score, easy, medium, hard, last_solved_at)
SELECT s.user_id,
       sum(CASE p.difficulty WHEN 'EASY' THEN 1 WHEN 'MEDIUM' THEN 3 ELSE 5 END),
       count(*) FILTER (WHERE p.difficulty = 'EASY'),
       count(*) FILTER (WHERE p.difficulty = 'MEDIUM'),
       count(*) FILTER (WHERE p.difficulty = 'HARD'),
       max(s.solved_at)
FROM solved_problem s JOIN problem p ON p.id = s.problem_id
GROUP BY s.user_id;
