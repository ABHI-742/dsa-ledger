-- Absolute session lifetime. Every refresh token carries the moment its session (family) must end, set at
-- login and copied unchanged on each refresh, so a session that keeps refreshing still ends. A token's own
-- expires_at never goes past it.
ALTER TABLE refresh_token ADD COLUMN session_expires_at TIMESTAMPTZ;

-- Sessions that exist already get the default limit (30 days) counted from their login.
UPDATE refresh_token t
SET session_expires_at = f.started + interval '30 days'
FROM (SELECT family_id, min(created_at) AS started FROM refresh_token GROUP BY family_id) f
WHERE t.family_id = f.family_id;

ALTER TABLE refresh_token ALTER COLUMN session_expires_at SET NOT NULL;
