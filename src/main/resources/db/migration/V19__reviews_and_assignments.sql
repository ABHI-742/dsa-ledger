SET lock_timeout = '5s';

-- Every attempt at a problem, solved or not: how long it took and how hard it felt (1 again, 2 hard, 3 good,
-- 4 easy). A review is an attempt at a problem that already had a review card.
CREATE TABLE attempt (
    id         BIGSERIAL   PRIMARY KEY,
    user_id    BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    problem_id BIGINT      NOT NULL REFERENCES problem (id) ON DELETE CASCADE,
    outcome    VARCHAR(10) NOT NULL CHECK (outcome IN ('SOLVED', 'PARTIAL', 'FAILED')),
    minutes    INT         CHECK (minutes BETWEEN 0 AND 600),
    rating     SMALLINT    NOT NULL CHECK (rating BETWEEN 1 AND 4),
    review     BOOLEAN     NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX idx_attempt_user ON attempt (user_id, id DESC);

-- The learner's own notes on a problem. Never sent to a model provider.
CREATE TABLE problem_note (
    user_id    BIGINT        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    problem_id BIGINT        NOT NULL REFERENCES problem (id) ON DELETE CASCADE,
    note       VARCHAR(4000) NOT NULL,
    updated_at TIMESTAMPTZ   NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, problem_id)
);

-- When to look at a solved problem again (SM-2 style). Due dates are days in the learner's time zone.
CREATE TABLE review_card (
    user_id          BIGINT       NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    problem_id       BIGINT       NOT NULL REFERENCES problem (id) ON DELETE CASCADE,
    due_on           DATE         NOT NULL,
    interval_days    INT          NOT NULL DEFAULT 1,
    ease             NUMERIC(4,2) NOT NULL DEFAULT 2.50,
    reps             INT          NOT NULL DEFAULT 0,
    lapses           INT          NOT NULL DEFAULT 0,
    last_reviewed_at TIMESTAMPTZ,
    PRIMARY KEY (user_id, problem_id)
);
CREATE INDEX idx_review_card_due ON review_card (user_id, due_on);

-- A first solve (by hand, sync or import) creates the card, due the next day in the learner's time zone. In the
-- database, so every way a solve is recorded is covered. Solves from before this migration get no card.
-- A zone name Postgres does not know (the app validates them with Java's list) falls back to UTC rather than
-- failing the solve.
CREATE FUNCTION review_card_for_solve() RETURNS trigger AS $$
DECLARE
    zone TEXT;
    due  DATE;
BEGIN
    SELECT time_zone INTO zone FROM app_user WHERE id = NEW.user_id;
    BEGIN
        due := (NEW.solved_at AT TIME ZONE coalesce(zone, 'UTC'))::date + 1;
    EXCEPTION WHEN invalid_parameter_value THEN
        due := (NEW.solved_at AT TIME ZONE 'UTC')::date + 1;
    END;
    INSERT INTO review_card (user_id, problem_id, due_on) VALUES (NEW.user_id, NEW.problem_id, due)
    ON CONFLICT DO NOTHING;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trg_review_card_for_solve AFTER INSERT ON solved_problem
    FOR EACH ROW EXECUTE FUNCTION review_card_for_solve();

-- Cohort assignments: problems to solve by a deadline. Completion is computed from solves, so a sync counts.
CREATE TABLE cohort_assignment (
    id                BIGSERIAL    PRIMARY KEY,
    cohort_id         BIGINT       NOT NULL REFERENCES cohort (id) ON DELETE CASCADE,
    title             VARCHAR(120) NOT NULL,
    due_at            TIMESTAMPTZ  NOT NULL,
    created_by        BIGINT       REFERENCES app_user (id) ON DELETE SET NULL,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now(),
    due_soon_notified BOOLEAN      NOT NULL DEFAULT false
);
CREATE INDEX idx_cohort_assignment_cohort ON cohort_assignment (cohort_id, due_at);
CREATE INDEX idx_cohort_assignment_due ON cohort_assignment (due_at) WHERE NOT due_soon_notified;

CREATE TABLE cohort_assignment_problem (
    assignment_id BIGINT NOT NULL REFERENCES cohort_assignment (id) ON DELETE CASCADE,
    problem_id    BIGINT NOT NULL REFERENCES problem (id) ON DELETE CASCADE,
    PRIMARY KEY (assignment_id, problem_id)
);
