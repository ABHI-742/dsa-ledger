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
            rows.add(new Object[] {lectureId, c.index(), c.startSeconds(), c.text(), literal(vectors.get(i))});
        }
        jdbc.batchUpdate("""
            INSERT INTO lecture_chunk (lecture_id, chunk_index, start_seconds, content, embedding)
            VALUES (?, ?, ?, ?, ?::vector)
            """, rows);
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
