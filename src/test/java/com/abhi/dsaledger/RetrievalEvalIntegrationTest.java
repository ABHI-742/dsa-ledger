package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.abhi.dsaledger.ai.EmbeddingClient;
import com.abhi.dsaledger.ai.HashingEmbeddingClient;
import com.abhi.dsaledger.ai.ModelFiles;
import com.abhi.dsaledger.ai.OnnxEmbeddingClient;
import com.abhi.dsaledger.rag.ChunkStore;
import com.abhi.dsaledger.rag.HybridRetriever;
import com.abhi.dsaledger.rag.HybridRetriever.Mode;
import com.abhi.dsaledger.rag.TranscriptChunker;
import com.abhi.dsaledger.rag.TranscriptParser;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Retrieval quality on a labelled set (src/test/resources/rag-eval.json): 6 sample lectures and 33
 * questions, each tagged lexical (shares words with the answer) or paraphrase (mostly does not).
 * A retrieved chunk counts as relevant if it comes from the expected lecture and contains the expected
 * phrase. Reports hit rate at 1 and 3 and MRR at 5 for each embedder and retrieval mode, writes the
 * table to target/rag-eval.md, and fails if quality drops below the floors measured when this was written.
 */
class RetrievalEvalIntegrationTest extends IntegrationTestBase {

    record Question(String q, String lecture, String expect, String kind) {
    }

    record Score(double hit1, double hit3, double mrr5, int n) {
    }

    @Autowired
    ChunkStore store;

    @Autowired
    JdbcTemplate jdbc;

    private final TranscriptChunker chunker = new TranscriptChunker(600, 120);

    @Test
    void retrievalQuality() throws Exception {
        JsonNode spec = json.readTree(getClass().getResourceAsStream("/rag-eval.json"));
        List<Question> questions = new ArrayList<>();
        spec.get("questions").forEach(n -> questions.add(new Question(n.get("q").asText(), n.get("lecture").asText(),
            n.get("expect").asText(), n.get("kind").asText())));

        Map<String, Map<String, Score>> results = new LinkedHashMap<>();
        HashingEmbeddingClient hashing = new HashingEmbeddingClient(384);
        evaluate("hashing", hashing, spec, questions, results, List.of(Mode.TEXT, Mode.VECTOR, Mode.HYBRID));

        boolean model = ModelFiles.present() || "true".equalsIgnoreCase(System.getenv("DSALEDGER_REQUIRE_MODEL"));
        if (model) {
            OnnxEmbeddingClient minilm = new OnnxEmbeddingClient(ModelFiles.requireOrSkip(), 256, 0, 384);
            try {
                evaluate("minilm", minilm, spec, questions, results, List.of(Mode.VECTOR, Mode.HYBRID));
            } finally {
                minilm.destroy();
            }
        }

        String table = render(results, questions);
        System.out.println(table);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "rag-eval.md"), table);

        // Floors: a little under the values measured on 2026-12-04, so a regression fails the build.
        assertThat(results.get("text").get("all").hit3()).isGreaterThanOrEqualTo(0.85);
        assertThat(results.get("hashing vector").get("all").hit3()).isGreaterThanOrEqualTo(0.75);
        if (model) {
            Score vector = results.get("minilm vector").get("all");
            Score hybrid = results.get("minilm hybrid").get("all");
            assertThat(vector.hit3()).isGreaterThanOrEqualTo(0.85);
            assertThat(hybrid.hit3()).isGreaterThanOrEqualTo(0.88);
            assertThat(hybrid.mrr5()).isGreaterThanOrEqualTo(vector.mrr5());
            // The semantic model must beat the lexical baseline on paraphrases, which is why it exists.
            assertThat(results.get("minilm vector").get("paraphrase").hit3())
                .isGreaterThan(results.get("hashing vector").get("paraphrase").hit3());
        }
    }

    private void evaluate(String name, EmbeddingClient embedder, JsonNode spec, List<Question> questions,
                          Map<String, Map<String, Score>> results, List<Mode> modes) throws Exception {
        Map<String, Long> lectureIds = new LinkedHashMap<>();
        for (JsonNode l : spec.get("lectures")) {
            Long id = jdbc.queryForObject("""
                INSERT INTO lecture (title, status, embedding_model) VALUES (?, 'READY', ?) RETURNING id
                """, Long.class, "eval: " + l.get("title").asText(), embedder.name());
            var chunks = chunker.chunk(TranscriptParser.parse(
                Files.readString(Path.of("samples", l.get("file").asText()))));
            store.insertAll(id, chunks, embedder.embed(chunks.stream().map(TranscriptChunker.Chunk::text).toList()));
            lectureIds.put(l.get("file").asText(), id);
        }
        try {
            HybridRetriever retriever = new HybridRetriever(store, embedder);
            List<float[]> qv = embedder.embed(questions.stream().map(Question::q).toList());
            for (Mode mode : modes) {
                List<Integer> ranks = new ArrayList<>(); // 1-based rank of first relevant hit, 0 if none in top 5
                for (int i = 0; i < questions.size(); i++) {
                    Question q = questions.get(i);
                    var hits = retriever.retrieve(q.q(), qv.get(i), 5, lectureIds.values(), mode);
                    int rank = 0;
                    for (int r = 0; r < hits.size(); r++) {
                        var c = hits.get(r).chunk();
                        if (c.lectureId() == lectureIds.get(q.lecture())
                            && c.content().toLowerCase(Locale.ROOT).contains(q.expect().toLowerCase(Locale.ROOT))) {
                            rank = r + 1;
                            break;
                        }
                    }
                    ranks.add(rank);
                }
                String key = mode == Mode.TEXT ? "text" : name + " " + mode.name().toLowerCase(Locale.ROOT);
                Map<String, Score> byKind = new LinkedHashMap<>();
                byKind.put("all", score(ranks, questions, null));
                byKind.put("lexical", score(ranks, questions, "lexical"));
                byKind.put("paraphrase", score(ranks, questions, "paraphrase"));
                results.put(key, byKind);
            }
        } finally {
            lectureIds.values().forEach(id -> jdbc.update("DELETE FROM lecture WHERE id = ?", id));
        }
    }

    private static Score score(List<Integer> ranks, List<Question> questions, String kind) {
        int n = 0;
        double hit1 = 0;
        double hit3 = 0;
        double mrr = 0;
        for (int i = 0; i < ranks.size(); i++) {
            if (kind != null && !kind.equals(questions.get(i).kind())) {
                continue;
            }
            n++;
            int r = ranks.get(i);
            if (r == 1) {
                hit1++;
            }
            if (r >= 1 && r <= 3) {
                hit3++;
            }
            if (r >= 1) {
                mrr += 1.0 / r;
            }
        }
        return new Score(hit1 / n, hit3 / n, mrr / n, n);
    }

    private static String render(Map<String, Map<String, Score>> results, List<Question> questions) {
        long lexical = questions.stream().filter(q -> q.kind().equals("lexical")).count();
        StringBuilder sb = new StringBuilder();
        sb.append("Retrieval evaluation: %d questions (%d lexical, %d paraphrase), 6 lectures, top 5%n%n"
            .formatted(questions.size(), lexical, questions.size() - lexical));
        sb.append("| Embedder / mode | Hit@1 | Hit@3 | MRR@5 | Hit@3 lexical | Hit@3 paraphrase |\n");
        sb.append("|---|---|---|---|---|---|\n");
        results.forEach((name, s) -> sb.append("| %s | %.2f | %.2f | %.2f | %.2f | %.2f |%n".formatted(name,
            s.get("all").hit1(), s.get("all").hit3(), s.get("all").mrr5(), s.get("lexical").hit3(),
            s.get("paraphrase").hit3())));
        return sb.toString();
    }
}
