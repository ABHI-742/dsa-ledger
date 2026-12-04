package com.abhi.dsaledger.rag;

import java.util.ArrayList;
import java.util.List;

import com.abhi.dsaledger.rag.TranscriptChunker.Chunk;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** pgvector access through plain JDBC: vectors go in and out as '[x,y,...]' text literals cast to vector. */
@Repository
public class ChunkStore {

    public record Hit(long lectureId, String title, String videoUrl, int chunkIndex, int startSeconds,
                      String content, double score) {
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

    /** Nearest chunks by cosine distance; score = 1 - distance, so 1.0 is identical direction. */
    public List<Hit> search(float[] query, int topK, Long lectureId) {
        String v = literal(query);
        String where = lectureId == null ? "" : "WHERE c.lecture_id = ?";
        String sql = """
            SELECT c.lecture_id, l.title, l.video_url, c.chunk_index, c.start_seconds, c.content,
                   1 - (c.embedding <=> ?::vector) AS score
            FROM lecture_chunk c JOIN lecture l ON l.id = c.lecture_id
            %s
            ORDER BY c.embedding <=> ?::vector
            LIMIT ?
            """.formatted(where);
        Object[] args = lectureId == null ? new Object[] {v, v, topK} : new Object[] {v, lectureId, v, topK};
        return jdbc.query(sql, (rs, i) -> new Hit(rs.getLong("lecture_id"), rs.getString("title"),
            rs.getString("video_url"), rs.getInt("chunk_index"), rs.getInt("start_seconds"),
            rs.getString("content"), rs.getDouble("score")), args);
    }

    public int countForLecture(long lectureId) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM lecture_chunk WHERE lecture_id = ?", Integer.class,
            lectureId);
        return n == null ? 0 : n;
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
