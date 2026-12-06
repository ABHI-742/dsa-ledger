-- A counter that every change to the searchable lecture index raises, in the same transaction as the change
-- (chunk swap, lecture deletion). Cached answers are keyed by it, so none can outlive the passages it quoted,
-- even if the answer cache (Redis) was unreachable when the change happened.
CREATE TABLE rag_index_version (
    id      SMALLINT PRIMARY KEY DEFAULT 1 CHECK (id = 1),
    version BIGINT   NOT NULL DEFAULT 0
);
INSERT INTO rag_index_version (id, version) VALUES (1, 0);
