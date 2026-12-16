-- Never wait long for a lock: an ALTER queued behind a long transaction blocks every query queued behind it.
SET lock_timeout = '5s';

-- An email change can be undone from the old address for a while: the "your address changed" notice carries a
-- single-use REVERT_EMAIL link, and password-change notices go to both addresses until the window closes.
ALTER TABLE app_user ADD COLUMN previous_email VARCHAR(254);
ALTER TABLE app_user ADD COLUMN previous_email_until TIMESTAMPTZ;

ALTER TABLE account_token DROP CONSTRAINT IF EXISTS account_token_purpose_check;
ALTER TABLE account_token ADD CONSTRAINT account_token_purpose_check
    CHECK (purpose IN ('PASSWORD_RESET', 'VERIFY_EMAIL', 'REVERT_EMAIL'));

-- A retried send re-renders the same email; its link must be the one already issued, not a new one that
-- cancels the link in the first copy. Tokens issued for a message remember which one.
ALTER TABLE account_token ADD COLUMN notification_id BIGINT;
CREATE UNIQUE INDEX uq_account_token_notification ON account_token (notification_id, purpose)
    WHERE notification_id IS NOT NULL;

-- Login looks users up by lower(username) (uq_app_user_username_lower); cohorts by member.
CREATE INDEX IF NOT EXISTS idx_cohort_member_user ON cohort_member (user_id);

-- A LeetCode account is synced only once its owner has shown it is theirs, by putting a code we generate in its
-- profile's "About me"; otherwise anyone could import someone else's submission history as their own.
ALTER TABLE app_user ADD COLUMN leetcode_link_code VARCHAR(40);
ALTER TABLE app_user ADD COLUMN leetcode_verified_at TIMESTAMPTZ;
-- Accounts linked before this check existed keep syncing.
UPDATE app_user SET leetcode_verified_at = now() WHERE leetcode_username IS NOT NULL;
