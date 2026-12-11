-- Notifications: one row per message the app decides to send, which is also the delivery log.
-- A row is created in the transaction of the event that caused it (a sync, a password change), and a job sends it.
CREATE TABLE notification (
    id           BIGSERIAL    PRIMARY KEY,
    user_id      BIGINT       REFERENCES app_user (id) ON DELETE CASCADE,
    type         VARCHAR(40)  NOT NULL,
    channel      VARCHAR(10)  NOT NULL DEFAULT 'EMAIL' CHECK (channel IN ('EMAIL')),
    status       VARCHAR(10)  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SENT', 'SKIPPED', 'FAILED')),
    -- Fixed at creation only when the message must go to a given address (the old one, after an email change);
    -- otherwise filled at send time with the account's address then.
    recipient    VARCHAR(254),
    subject      VARCHAR(200),
    params       JSONB        NOT NULL DEFAULT '{}'::jsonb, -- what the template needs; never a link token
    -- At most one notification ever per dedupe key (one streak reminder per user and day).
    dedupe_key   VARCHAR(160),
    -- At most one PENDING notification per collapse key (repeated reset requests send one email).
    collapse_key VARCHAR(160),
    reason       VARCHAR(300),                          -- why it was skipped, or the last error
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now(),
    sent_at      TIMESTAMPTZ
);
CREATE UNIQUE INDEX uq_notification_dedupe ON notification (dedupe_key) WHERE dedupe_key IS NOT NULL;
CREATE UNIQUE INDEX uq_notification_pending ON notification (collapse_key)
    WHERE collapse_key IS NOT NULL AND status = 'PENDING';
CREATE INDEX idx_notification_user ON notification (user_id, created_at DESC);
CREATE INDEX idx_notification_status ON notification (status, created_at DESC);

-- Opt-ins and opt-outs. A type with no row uses its default (NotificationType.defaultEnabled).
CREATE TABLE notification_preference (
    user_id  BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    type     VARCHAR(40) NOT NULL,
    enabled  BOOLEAN     NOT NULL,
    PRIMARY KEY (user_id, type)
);

-- The learner's time zone: when streak reminders and digests go out, and where a day starts for streaks.
ALTER TABLE app_user ADD COLUMN time_zone VARCHAR(64) NOT NULL DEFAULT 'UTC';
-- Secret in unsubscribe links, so a link can turn off one kind of email without signing in. Random per user;
-- it can only change notification preferences, so it is stored as is (the email needs it at send time).
ALTER TABLE app_user ADD COLUMN unsubscribe_secret CHAR(32) NOT NULL DEFAULT replace(gen_random_uuid()::text, '-', '');
