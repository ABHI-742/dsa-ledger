-- Hashes now carry their algorithm as a prefix ({bcrypt}, {argon2}, ...) so the algorithm can change without
-- breaking existing logins. Argon2 hashes with their prefix are longer than 100 characters.
ALTER TABLE app_user ALTER COLUMN password_hash TYPE VARCHAR(255);
UPDATE app_user SET password_hash = '{bcrypt}' || password_hash WHERE password_hash NOT LIKE '{%';

-- Usernames are compared case-insensitively; enforce that in the database too, so two concurrent sign-ups
-- as "Maya" and "maya" cannot both succeed.
CREATE UNIQUE INDEX uq_app_user_username_lower ON app_user (lower(username));
