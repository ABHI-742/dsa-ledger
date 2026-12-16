SET lock_timeout = '5s';

-- In-app inbox: the same notification table, with a second channel. An IN_APP row is written SENT with its title
-- and text, needs no job, and stays until it is read or purged.
ALTER TABLE notification DROP CONSTRAINT IF EXISTS notification_channel_check;
ALTER TABLE notification ADD CONSTRAINT notification_channel_check CHECK (channel IN ('EMAIL', 'IN_APP'));
ALTER TABLE notification ADD COLUMN body VARCHAR(1000);
ALTER TABLE notification ADD COLUMN read_at TIMESTAMPTZ;
CREATE INDEX idx_notification_inbox ON notification (user_id, id DESC) WHERE channel = 'IN_APP';
CREATE INDEX idx_notification_unread ON notification (user_id) WHERE channel = 'IN_APP' AND read_at IS NULL;

-- Model use per user, day, model and purpose, upserted after each answer. Cost in millionths of a dollar, from the
-- configured per-model prices (0 when a model has none).
CREATE TABLE llm_usage (
    user_id     BIGINT      NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    day         DATE        NOT NULL,
    model       VARCHAR(80) NOT NULL,
    purpose     VARCHAR(20) NOT NULL,
    calls       INT         NOT NULL DEFAULT 0,
    input       BIGINT      NOT NULL DEFAULT 0,
    output      BIGINT      NOT NULL DEFAULT 0,
    cache_read  BIGINT      NOT NULL DEFAULT 0,
    cost_micros BIGINT      NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, day, model, purpose)
);
CREATE INDEX idx_llm_usage_day ON llm_usage (day);

-- A per-user daily token budget; NULL uses the role's default (dsaledger.ai-budget.*).
ALTER TABLE app_user ADD COLUMN llm_daily_token_budget INT CHECK (llm_daily_token_budget >= 0);
