-- Which embedder produced a lecture's vectors. Vectors from different models are not comparable, so
-- vector search only looks at lectures embedded with the current model (full-text search sees all).
ALTER TABLE lecture ADD COLUMN embedding_model VARCHAR(80) NOT NULL DEFAULT 'hashing';

-- Full-text side of hybrid retrieval, kept in sync by Postgres itself.
ALTER TABLE lecture_chunk
    ADD COLUMN content_tsv tsvector GENERATED ALWAYS AS (to_tsvector('english', content)) STORED;
CREATE INDEX idx_lecture_chunk_tsv ON lecture_chunk USING gin (content_tsv);

-- Ingest becomes a background job: the transcript is kept so the job (and later re-indexing with a new
-- embedding model) can rebuild chunks from it.
ALTER TABLE lecture ADD COLUMN status VARCHAR(12) NOT NULL DEFAULT 'READY'
    CHECK (status IN ('PROCESSING', 'READY', 'FAILED'));
ALTER TABLE lecture ADD COLUMN error VARCHAR(300);

-- Separate table so listing lectures never drags megabytes of transcript along.
CREATE TABLE lecture_transcript (
    lecture_id BIGINT PRIMARY KEY REFERENCES lecture (id) ON DELETE CASCADE,
    content    TEXT   NOT NULL
);
