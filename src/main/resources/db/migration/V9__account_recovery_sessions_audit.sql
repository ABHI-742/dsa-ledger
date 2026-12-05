-- Email for account recovery. Only a verified address can receive reset links, and only verified addresses
-- are unique: an unverified claim on someone else's address cannot block them.
ALTER TABLE app_user ADD COLUMN email VARCHAR(254);
ALTER TABLE app_user ADD COLUMN email_verified_at TIMESTAMPTZ;
CREATE UNIQUE INDEX uq_app_user_verified_email ON app_user (lower(email)) WHERE email_verified_at IS NOT NULL;

-- Set for the bootstrap admin: until the password is changed, its tokens can do nothing else.
ALTER TABLE app_user ADD COLUMN password_change_required BOOLEAN NOT NULL DEFAULT FALSE;

-- Single-use tokens sent by email (password reset, email verification). Only the SHA-256 is stored.
CREATE TABLE account_token (
    id          BIGSERIAL    PRIMARY KEY,
    user_id     BIGINT       NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    purpose     VARCHAR(20)  NOT NULL CHECK (purpose IN ('PASSWORD_RESET', 'VERIFY_EMAIL')),
    token_hash  CHAR(64)     NOT NULL UNIQUE,
    email       VARCHAR(254) NOT NULL,          -- the address the link went to
    expires_at  TIMESTAMPTZ  NOT NULL,
    used_at     TIMESTAMPTZ,
    created_at  TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX idx_account_token_user ON account_token (user_id, purpose);
CREATE INDEX idx_account_token_expiry ON account_token (expires_at);

-- Sessions: where each login came from, shown in the session list.
ALTER TABLE refresh_token ADD COLUMN user_agent VARCHAR(200);
ALTER TABLE refresh_token ADD COLUMN ip VARCHAR(64);
CREATE INDEX idx_refresh_user ON refresh_token (user_id);

-- Security audit log: append-only (rows can be purged by age, never edited).
CREATE TABLE security_event (
    id           BIGSERIAL    PRIMARY KEY,
    occurred_at  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    type         VARCHAR(40)  NOT NULL,
    user_id      BIGINT,                         -- no FK: the record outlives the account
    username     VARCHAR(40),                    -- as typed, for failed logins with no matching account
    ip           VARCHAR(64),
    user_agent   VARCHAR(200),
    request_id   VARCHAR(64),
    details      JSONB
);
CREATE INDEX idx_security_event_user ON security_event (user_id, occurred_at DESC);
CREATE INDEX idx_security_event_type ON security_event (type, occurred_at DESC);
CREATE INDEX idx_security_event_time ON security_event (occurred_at);

CREATE FUNCTION security_event_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'security_event rows cannot be modified';
END $$;
CREATE TRIGGER security_event_no_update BEFORE UPDATE ON security_event
    FOR EACH ROW EXECUTE FUNCTION security_event_immutable();
