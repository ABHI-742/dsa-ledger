package com.abhi.dsaledger.rag;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.rag.TranscriptChunker.Chunk;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * pgvector and full-text access through plain JDBC. Vectors go in and out as '[x,y,...]' literals cast to
 * vector. Each search returns a ranking (chunk id plus that list's own score); {@link #fetch} loads the
 * text for the chunks that survive fusion.
 */
@Repository
public class ChunkStore {

    public record Ranked(long chunkId, double score) {
    }

    public record StoredChunk(long chunkId, long lectureId, String title, String videoUrl, int chunkIndex,
                              int startSeconds, String content) {
    }

    private final JdbcTemplate jdbc;

    public ChunkStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insertAll(long lectureId, List<Chunk> chunks, List<float[]> vectors) {
        List<Object[]> rows = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            Chunk c = chunks.get(i);
            rows.add(new Object[] {lectureId, c.index(), c.startSeconds(), c.text(), literal(vectors.get(i)),
                sha256(c.text())});
        }
        jdbc.batchUpdate("""
            INSERT INTO lecture_chunk (lecture_id, chunk_index, start_seconds, content, embedding, content_sha256)
            VALUES (?, ?, ?, ?, ?::vector, ?)
            """, rows);
    }

    /**
     * Vectors already stored for chunks with these exact texts, from lectures embedded with {@code model}, keyed by
     * the text's SHA-256. Lets re-indexing embed only the chunks whose text is new.
     */
    public Map<String, float[]> embeddedByHash(Collection<String> hashes, String model) {
        Map<String, float[]> out = new HashMap<>();
        List<String> all = List.copyOf(new java.util.LinkedHashSet<>(hashes));
        for (int from = 0; from < all.size(); from += 1000) {
            List<String> batch = all.subList(from, Math.min(all.size(), from + 1000));
            List<Object> args = new ArrayList<>(List.of(model));
            args.addAll(batch);
            jdbc.query("""
                SELECT DISTINCT ON (c.content_sha256) c.content_sha256, c.embedding::text
                FROM lecture_chunk c JOIN lecture l ON l.id = c.lecture_id
                WHERE l.embedding_model = ? AND c.content_sha256 IN (%s)
                """.formatted(String.join(",", Collections.nCopies(batch.size(), "?"))),
                rs -> {
                    out.put(rs.getString(1), parse(rs.getString(2)));
                }, args.toArray());
        }
        return out;
    }

    static String sha256(String text) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static float[] parse(String literal) {
        String body = literal.substring(1, literal.length() - 1);
        if (body.isEmpty()) {
            return new float[0];
        }
        String[] parts = body.split(",");
        float[] v = new float[parts.length];
        for (int i = 0; i < parts.length; i++) {
            v[i] = Float.parseFloat(parts[i]);
        }
        return v;
    }

    public void saveTranscript(long lectureId, String transcript) {
        jdbc.update("INSERT INTO lecture_transcript (lecture_id, content) VALUES (?, ?)", lectureId, transcript);
    }

    public java.util.Optional<String> loadTranscript(long lectureId) {
        return jdbc.query("SELECT content FROM lecture_transcript WHERE lecture_id = ?",
            (rs, i) -> rs.getString(1), lectureId).stream().findFirst();
    }

    public boolean hasTranscript(long lectureId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM lecture_transcript WHERE lecture_id = ?)", Boolean.class, lectureId));
    }

    /** Raises the index version; call inside the transaction that changes chunks or deletes a lecture. */
    public void bumpIndexVersion() {
        jdbc.update("UPDATE rag_index_version SET version = version + 1 WHERE id = 1");
    }

    public long indexVersion() {
        Long v = jdbc.queryForObject("SELECT version FROM rag_index_version WHERE id = 1", Long.class);
        return v == null ? 0 : v;
    }

    public void deleteForLecture(long lectureId) {
        jdbc.update("DELETE FROM lecture_chunk WHERE lecture_id = ?", lectureId);
    }

    /** Nearest chunks by cosine distance among lectures embedded with {@code model}; score = cosine similarity. */
    public List<Ranked> vectorRanking(float[] query, int limit, Collection<Long> lectureIds, String model) {
        String v = literal(query);
        List<Object> args = new ArrayList<>(List.of(v, model));
        String filter = lectureFilter(lectureIds, args);
        args.add(v);
        args.add(limit);
        return jdbc.query("""
            SELECT c.id, 1 - (c.embedding <=> ?::vector) AS score
            FROM lecture_chunk c JOIN lecture l ON l.id = c.lecture_id
            WHERE l.embedding_model = ? %s
            ORDER BY c.embedding <=> ?::vector
            LIMIT ?
            """.formatted(filter), (rs, i) -> new Ranked(rs.getLong(1), rs.getDouble(2)), args.toArray());
    }

    /**
     * Full-text ranking. The question's lexemes are OR-ed (plainto_tsquery would AND them, and a
     * natural-language question rarely has every word in one chunk), then ranked with ts_rank normalised
     * by document length so long chunks do not win just for being long.
     */
    public List<Ranked> textRanking(String question, int limit, Collection<Long> lectureIds) {
        List<Object> args = new ArrayList<>(List.of(question));
        String filter = lectureFilter(lectureIds, args);
        args.add(limit);
        return jdbc.query("""
            WITH q AS (SELECT replace(plainto_tsquery('english', ?)::text, '&', '|')::tsquery AS query)
            SELECT c.id, ts_rank(c.content_tsv, q.query, 1) AS score
            FROM lecture_chunk c CROSS JOIN q
            WHERE c.content_tsv @@ q.query %s
            ORDER BY score DESC, c.id
            LIMIT ?
            """.formatted(filter), (rs, i) -> new Ranked(rs.getLong(1), rs.getDouble(2)), args.toArray());
    }

    public Map<Long, StoredChunk> fetch(Collection<Long> chunkIds) {
        if (chunkIds.isEmpty()) {
            return Map.of();
        }
        String in = String.join(",", Collections.nCopies(chunkIds.size(), "?"));
        Map<Long, StoredChunk> out = new HashMap<>();
        jdbc.query("""
            SELECT c.id, c.lecture_id, l.title, l.video_url, c.chunk_index, c.start_seconds, c.content
            FROM lecture_chunk c JOIN lecture l ON l.id = c.lecture_id
            WHERE c.id IN (%s)
            """.formatted(in), rs -> {
            out.put(rs.getLong(1), new StoredChunk(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                rs.getInt(5), rs.getInt(6), rs.getString(7)));
        }, chunkIds.toArray());
        return out;
    }

    public int countForLecture(long lectureId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM lecture_chunk WHERE lecture_id = ?", Integer.class,
            lectureId);
        return n == null ? 0 : n;
    }

    private static String lectureFilter(Collection<Long> lectureIds, List<Object> args) {
        if (lectureIds == null) {
            return "";
        }
        if (lectureIds.isEmpty()) {
            return "AND false";
        }
        args.addAll(lectureIds);
        return "AND c.lecture_id IN (" + String.join(",", Collections.nCopies(lectureIds.size(), "?")) + ")";
    }

    static String literal(float[] v) {
        StringBuilder sb = new StringBuilder(v.length * 10).append('[');
        for (int i = 0; i < v.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(v[i]);
        }
        return sb.append(']').toString();
    }
}
