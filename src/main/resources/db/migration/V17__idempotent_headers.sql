SET lock_timeout = '5s';

-- Headers a replayed response must repeat (Location, Retry-After), one "Name: value" per line.
ALTER TABLE idempotency_key ADD COLUMN headers TEXT;
