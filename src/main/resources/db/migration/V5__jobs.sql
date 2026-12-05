-- Durable background jobs. Workers claim with FOR UPDATE SKIP LOCKED, hold a lease while running, and
-- either finish (DONE), go back to QUEUED with a backoff delay, or end in DEAD after max_attempts.
CREATE TABLE job (
    id           BIGSERIAL    PRIMARY KEY,
    type         VARCHAR(40)  NOT NULL,
    payload      JSONB        NOT NULL DEFAULT '{}',
    status       VARCHAR(8)   NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED', 'RUNNING', 'DONE', 'DEAD')),
    attempts     INT          NOT NULL DEFAULT 0,
    max_attempts INT          NOT NULL,
    run_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    locked_by    VARCHAR(80),
    locked_until TIMESTAMPTZ,
    last_error   VARCHAR(500),
    result       JSONB,
    dedupe_key   VARCHAR(120),
    owner_id     BIGINT       REFERENCES app_user (id) ON DELETE SET NULL,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    finished_at  TIMESTAMPTZ
);
-- What the claim query scans: ready jobs in run_at order.
CREATE INDEX idx_job_ready ON job (run_at) WHERE status = 'QUEUED';
-- What the lease reaper scans.
CREATE INDEX idx_job_lease ON job (locked_until) WHERE status = 'RUNNING';
-- At most one pending job per dedupe key (e.g. one queued sync per user).
CREATE UNIQUE INDEX uq_job_dedupe ON job (dedupe_key) WHERE status IN ('QUEUED', 'RUNNING');
CREATE INDEX idx_job_finished ON job (finished_at) WHERE status IN ('DONE', 'DEAD');

-- ShedLock: scheduled tasks run on one instance at a time.
CREATE TABLE shedlock (
    name       VARCHAR(64)  PRIMARY KEY,
    lock_until TIMESTAMPTZ  NOT NULL,
    locked_at  TIMESTAMPTZ  NOT NULL,
    locked_by  VARCHAR(255) NOT NULL
);
