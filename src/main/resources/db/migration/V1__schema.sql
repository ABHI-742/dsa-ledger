CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE app_user (
    id                BIGSERIAL PRIMARY KEY,
    username          VARCHAR(40)  NOT NULL UNIQUE,
    password_hash     VARCHAR(100) NOT NULL,
    role              VARCHAR(10)  NOT NULL DEFAULT 'USER',
    leetcode_username VARCHAR(60),
    sync_status       VARCHAR(12)  NOT NULL DEFAULT 'NEVER',
    sync_error        VARCHAR(300),
    last_synced_at    TIMESTAMPTZ,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE problem (
    id         BIGSERIAL PRIMARY KEY,
    slug       VARCHAR(120) NOT NULL UNIQUE,
    title      VARCHAR(200) NOT NULL,
    difficulty VARCHAR(6)   NOT NULL CHECK (difficulty IN ('EASY', 'MEDIUM', 'HARD')),
    url        VARCHAR(300),
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE problem_topic (
    problem_id BIGINT      NOT NULL REFERENCES problem (id) ON DELETE CASCADE,
    topic      VARCHAR(40) NOT NULL,
    PRIMARY KEY (problem_id, topic)
);
CREATE INDEX idx_problem_topic_topic ON problem_topic (topic);

-- One row per (user, problem): re-syncing or re-marking never double counts.
CREATE TABLE solved_problem (
    user_id    BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    problem_id BIGINT      NOT NULL REFERENCES problem (id) ON DELETE CASCADE,
    solved_at  TIMESTAMPTZ NOT NULL,
    source     VARCHAR(10) NOT NULL CHECK (source IN ('MANUAL', 'LEETCODE')),
    PRIMARY KEY (user_id, problem_id)
);
CREATE INDEX idx_solved_problem_problem ON solved_problem (problem_id);

CREATE TABLE cohort (
    id         BIGSERIAL PRIMARY KEY,
    name       VARCHAR(80) NOT NULL,
    join_code  VARCHAR(12) NOT NULL UNIQUE,
    owner_id   BIGINT      NOT NULL REFERENCES app_user (id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE cohort_member (
    cohort_id BIGINT      NOT NULL REFERENCES cohort (id) ON DELETE CASCADE,
    user_id   BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    joined_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (cohort_id, user_id)
);

CREATE TABLE lecture (
    id         BIGSERIAL PRIMARY KEY,
    title      VARCHAR(200) NOT NULL,
    video_url  VARCHAR(300),
    created_at TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE lecture_topic (
    lecture_id BIGINT      NOT NULL REFERENCES lecture (id) ON DELETE CASCADE,
    topic      VARCHAR(40) NOT NULL,
    PRIMARY KEY (lecture_id, topic)
);

-- 384 dimensions: the offline hashing embedder's size, and a size OpenAI-compatible
-- embedding endpoints can be asked for, so both providers fit the same column.
CREATE TABLE lecture_chunk (
    id            BIGSERIAL PRIMARY KEY,
    lecture_id    BIGINT       NOT NULL REFERENCES lecture (id) ON DELETE CASCADE,
    chunk_index   INT          NOT NULL,
    start_seconds INT          NOT NULL,
    content       TEXT         NOT NULL,
    embedding     vector(384)  NOT NULL,
    UNIQUE (lecture_id, chunk_index)
);
CREATE INDEX idx_lecture_chunk_embedding ON lecture_chunk USING hnsw (embedding vector_cosine_ops);
