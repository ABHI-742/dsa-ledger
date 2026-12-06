-- SHA-256 (hex) of a chunk's text, written by the application. Re-indexing looks up chunks with the same text
-- already embedded by the current model and reuses their vectors instead of embedding them again. Rows from
-- before this migration stay NULL and are simply never reused.
ALTER TABLE lecture_chunk ADD COLUMN content_sha256 CHAR(64);
CREATE INDEX idx_lecture_chunk_content_sha256 ON lecture_chunk (content_sha256);
