-- Bumped on a password change. Access tokens carry the version they were issued under ("tv" claim) and are
-- refused once it moves on, so a password change ends every session, not only the refresh tokens.
ALTER TABLE app_user ADD COLUMN token_version INT NOT NULL DEFAULT 0;
