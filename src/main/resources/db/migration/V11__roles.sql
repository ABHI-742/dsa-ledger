-- Roles: USER, MODERATOR (content and its jobs), ADMIN (everything). The database refuses any other value,
-- so a typo in a manual UPDATE cannot create a role the application does not know.
ALTER TABLE app_user ADD CONSTRAINT ck_app_user_role CHECK (role IN ('USER', 'MODERATOR', 'ADMIN'));
