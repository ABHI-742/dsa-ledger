-- Rotating refresh tokens. Only a SHA-256 of each token is stored, so a database leak does not leak sessions.
-- Every login starts a family; each refresh marks the presented token used and issues the next one in the
-- same family. Presenting an already-used token means it was copied: the whole family is revoked.
CREATE TABLE refresh_token (
    id          BIGSERIAL    PRIMARY KEY,
    user_id     BIGINT       NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    family_id   UUID         NOT NULL,
    token_hash  CHAR(64)     NOT NULL UNIQUE,
    expires_at  TIMESTAMPTZ  NOT NULL,
    used_at     TIMESTAMPTZ,
    revoked_at  TIMESTAMPTZ,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_refresh_family ON refresh_token (family_id);
CREATE INDEX idx_refresh_expiry ON refresh_token (expires_at);

-- Idempotency-Key: the first request with a key runs; repeats get the stored response.
CREATE TABLE idempotency_key (
    user_id       BIGINT       NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    idem_key      VARCHAR(100) NOT NULL,
    method        VARCHAR(10)  NOT NULL,
    path          VARCHAR(300) NOT NULL,
    request_hash  CHAR(64)     NOT NULL,
    status        INT,                      -- NULL while the first request is still running
    content_type  VARCHAR(100),
    body          TEXT,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, idem_key)
);
CREATE INDEX idx_idempotency_created ON idempotency_key (created_at);
