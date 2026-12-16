package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.ai.ModelFiles;
import com.abhi.dsaledger.ai.OnnxEmbeddingClient;
import com.abhi.dsaledger.rag.ChunkStore;
import com.abhi.dsaledger.rag.Groundedness;
import com.abhi.dsaledger.rag.HybridRetriever;
import com.abhi.dsaledger.rag.HybridRetriever.Mode;
import com.abhi.dsaledger.rag.TranscriptChunker;
import com.abhi.dsaledger.rag.TranscriptParser;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Faithfulness of answers, as the groundedness scorer judges it, on hand-labelled answers
 * (src/test/resources/rag-faithfulness.json): for 12 questions, one answer that restates the retrieved passages,
 * one that adds claims they never make, and one that reuses their words to say the opposite. Each answer is
 * scored against the passages the application would retrieve for its question (MiniLM, hybrid, top 4).
 *
 * <p>Reports, per kind, the mean groundedness and the share of answers flagged (groundedness below
 * {@link LectureServiceGroundedness#FLAG_BELOW}), plus the AUROC for faithful against unsupported. Writes
 * target/rag-faithfulness.md. No LLM is called: the answers are fixed, so this measures the judge, not a model.
 */
class AnswerFaithfulnessEvalTest extends IntegrationTestBase {

    /** Where the application's own thresholds live, so the eval tests what runs. */
    static final class LectureServiceGroundedness {
        static final double FLAG_BELOW = com.abhi.dsaledger.rag.LectureService.GROUNDED_FLAG_BELOW;
    }

    @Autowired
    ChunkStore store;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void groundednessSeparatesFaithfulFromUnsupportedAnswers() throws Exception {
        JsonNode eval = json.readTree(getClass().getResourceAsStream("/rag-eval.json"));
        JsonNode labelled = json.readTree(getClass().getResourceAsStream("/rag-faithfulness.json"));
        OnnxEmbeddingClient minilm = new OnnxEmbeddingClient(ModelFiles.requireOrSkip(), 256, 0, 384);
        Groundedness judge = com.abhi.dsaledger.rag.LectureService.groundedness(minilm);
        TranscriptChunker chunker = new TranscriptChunker(600, 120);
        List<Long> ids = new ArrayList<>();
        Map<String, List<Double>> scores = new LinkedHashMap<>();
        List.of("faithful", "unsupported", "contradiction").forEach(k -> scores.put(k, new ArrayList<>()));
        StringBuilder detail = new StringBuilder();
        try {
            for (JsonNode l : eval.get("lectures")) {
                Long id = jdbc.queryForObject("""
                    INSERT INTO lecture (title, status, embedding_model) VALUES (?, 'READY', ?) RETURNING id
                    """, Long.class, "faithfulness: " + l.get("title").asString(), minilm.name());
                var chunks = chunker.chunk(TranscriptParser.parse(
                    Files.readString(Path.of("samples", l.get("file").asString()))));
                store.insertAll(id, chunks, minilm.embed(chunks.stream().map(TranscriptChunker.Chunk::text).toList()));
                ids.add(id);
            }
            HybridRetriever retriever = new HybridRetriever(store, minilm);
            for (JsonNode a : labelled.get("answers")) {
                String q = a.get("q").asString();
                List<String> passages = retriever.retrieve(q, minilm.embed(List.of(q)).get(0), 4, ids, Mode.HYBRID)
                    .stream().map(h -> h.chunk().content()).toList();
                for (String kind : scores.keySet()) {
                    Groundedness.Result r = judge.score(a.get(kind).asString(), passages);
                    scores.get(kind).add(r.score());
                    detail.append("| %s | %s | %.2f | %s |%n".formatted(q, kind, r.score(),
                        judge.support(a.get(kind).asString(), passages).stream()
                            .map(c -> "%.2f/%.2f".formatted(c.similarity(), c.coverage())).toList()));
                }
            }
        } finally {
            ids.forEach(id -> jdbc.update("DELETE FROM lecture WHERE id = ?", id));
            minilm.destroy();
        }

        double flag = LectureServiceGroundedness.FLAG_BELOW;
        StringBuilder table = new StringBuilder("Answer faithfulness: %d questions, groundedness from MiniLM similarity "
            .formatted(scores.get("faithful").size()) + "and word coverage against the top 4 hybrid passages\n\n");
        table.append("| Answer kind | Mean groundedness | Flagged (below %.2f) |%n".formatted(flag));
        table.append("|---|---|---|\n");
        scores.forEach((kind, s) -> table.append("| %s | %.2f | %.2f |%n".formatted(kind,
            s.stream().mapToDouble(Double::doubleValue).average().orElse(0), flagged(s, flag))));
        double auroc = auroc(scores.get("faithful"), scores.get("unsupported"));
        table.append("%nAUROC, faithful against unsupported: %.2f%n%n".formatted(auroc));
        table.append("| Question | Kind | Groundedness | Claims: similarity/coverage |\n|---|---|---|---|\n")
            .append(detail);
        System.out.println(table);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "rag-faithfulness.md"), table);

        // Floors from the run on 2026-12-11. Contradictions are reported, not asserted: see Groundedness.
        assertThat(auroc).isGreaterThanOrEqualTo(0.95);
        assertThat(flagged(scores.get("faithful"), flag)).isLessThanOrEqualTo(0.1);
        assertThat(flagged(scores.get("unsupported"), flag)).isGreaterThanOrEqualTo(0.9);
    }

    private static double flagged(List<Double> scores, double below) {
        return scores.stream().filter(s -> s < below).count() / (double) scores.size();
    }

    private static double auroc(List<Double> positive, List<Double> negative) {
        double wins = 0;
        for (double p : positive) {
            for (double n : negative) {
                wins += p > n ? 1 : p == n ? 0.5 : 0;
            }
        }
        return wins / (positive.size() * negative.size());
    }
}
