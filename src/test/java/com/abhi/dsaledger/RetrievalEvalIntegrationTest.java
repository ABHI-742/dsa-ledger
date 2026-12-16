package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.abhi.dsaledger.ai.EmbeddingClient;
import com.abhi.dsaledger.ai.HashingEmbeddingClient;
import com.abhi.dsaledger.ai.ModelFiles;
import com.abhi.dsaledger.ai.OnnxCrossEncoder;
import com.abhi.dsaledger.ai.OnnxEmbeddingClient;
import com.abhi.dsaledger.ai.Reranker;
import com.abhi.dsaledger.rag.ChunkStore;
import com.abhi.dsaledger.rag.Confidence;
import com.abhi.dsaledger.rag.HybridRetriever;
import com.abhi.dsaledger.rag.HybridRetriever.Hit;
import com.abhi.dsaledger.rag.HybridRetriever.Mode;
import com.abhi.dsaledger.rag.TranscriptChunker;
import com.abhi.dsaledger.rag.TranscriptParser;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Retrieval quality on a labelled set (src/test/resources/rag-eval.json): 6 sample lectures, 33 answerable
 * questions, each tagged lexical (shares words with the answer) or paraphrase (mostly does not), and 16
 * questions no lecture covers.
 *
 * <p>A chunk is relevant to a question if it comes from the expected lecture and contains the expected phrase.
 * Chunks overlap, so a phrase can sit in two of them: every such chunk counts, which is what recall needs.
 * Reported for each embedder, retrieval mode and reranker setting, over the top 5:
 * <ul>
 *   <li>Hit@k: a relevant chunk is in the top k. MRR@5: mean of 1 / rank of the first relevant chunk.</li>
 *   <li>P@3: share of the top 3 that is relevant. R@3: share of all relevant chunks found in the top 3.</li>
 *   <li>nDCG@5: rank-discounted gain of the relevant chunks, against the best possible order.</li>
 *   <li>AUROC: how well the confidence score separates answerable from unanswerable questions (0.5 is chance).
 *       Refusals: at {@link #MIN_CONFIDENCE}, the share of unanswerable questions that would be refused, and of
 *       answerable ones that would be refused by mistake.</li>
 * </ul>
 * Writes the table to target/rag-eval.md and fails if quality drops below the floors measured when this was
 * written.
 */
class RetrievalEvalIntegrationTest extends IntegrationTestBase {

    record Question(String q, String lecture, String expect, String kind) {
    }

    record Score(double hit1, double hit3, double mrr5, double p3, double r3, double ndcg5, int n) {
    }

    /** @param answerable the confidence score for each answerable question; unanswerable likewise */
    record ConfidenceScore(double auroc, double refusedUnanswerable, double refusedAnswerable) {
    }

    record Config(String label, Mode mode, boolean rerank) {
    }

    record Result(Map<String, Score> byKind, ConfidenceScore confidence) {
    }

    /**
     * The refusal threshold reported here. Refusal is off by default (RAG_MIN_CONFIDENCE=0): on this set the
     * cross-encoder gives near-zero scores to some vague paraphrases that a lecture does answer, so any threshold
     * that refuses most unanswerable questions also refuses a few answerable ones. This shows the trade-off.
     */
    static final double MIN_CONFIDENCE = 0.005;

    @Autowired
    ChunkStore store;

    @Autowired
    JdbcTemplate jdbc;

    private final TranscriptChunker chunker = new TranscriptChunker(600, 120);

    @Test
    void retrievalQuality() throws Exception {
        JsonNode spec = json.readTree(getClass().getResourceAsStream("/rag-eval.json"));
        List<Question> questions = new ArrayList<>();
        spec.get("questions").forEach(n -> questions.add(new Question(n.get("q").asString(), n.get("lecture").asString(),
            n.get("expect").asString(), n.get("kind").asString())));
        List<String> unanswerable = new ArrayList<>();
        spec.get("unanswerable").forEach(n -> unanswerable.add(n.get("q").asString()));

        boolean requireModels = "true".equalsIgnoreCase(System.getenv("DSALEDGER_REQUIRE_MODEL"));
        OnnxCrossEncoder crossEncoder = ModelFiles.rerankerPresent() || requireModels
            ? new OnnxCrossEncoder(ModelFiles.requireRerankerOrSkip(), 512, 0) : null;
        Timed reranker = crossEncoder == null ? null : new Timed(crossEncoder);
        Map<String, Result> results = new LinkedHashMap<>();
        try {
            HashingEmbeddingClient hashing = new HashingEmbeddingClient(384);
            List<Config> hashingConfigs = new ArrayList<>(List.of(new Config("text", Mode.TEXT, false),
                new Config("hashing vector", Mode.VECTOR, false), new Config("hashing hybrid", Mode.HYBRID, false)));
            if (reranker != null) {
                hashingConfigs.add(new Config("hashing hybrid + rerank", Mode.HYBRID, true));
            }
            evaluate(hashing, reranker, spec, questions, unanswerable, results, hashingConfigs);

            boolean model = ModelFiles.present() || requireModels;
            if (model) {
                OnnxEmbeddingClient minilm = new OnnxEmbeddingClient(ModelFiles.requireOrSkip(), 256, 0, 384);
                try {
                    List<Config> configs = new ArrayList<>(List.of(new Config("minilm vector", Mode.VECTOR, false),
                        new Config("minilm hybrid", Mode.HYBRID, false)));
                    if (reranker != null) {
                        configs.add(new Config("minilm hybrid + rerank", Mode.HYBRID, true));
                    }
                    evaluate(minilm, reranker, spec, questions, unanswerable, results, configs);
                } finally {
                    minilm.destroy();
                }
            }
        } finally {
            if (crossEncoder != null) {
                crossEncoder.destroy();
            }
        }

        String table = render(results, questions, unanswerable.size());
        if (reranker != null && reranker.calls > 0) {
            table += "%nReranking %d candidates took %.0f ms per question on average (CPU, %d questions).%n"
                .formatted(20, reranker.nanos / 1e6 / reranker.calls, reranker.calls);
        }
        System.out.println(table);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target", "rag-eval.md"), table);

        // Floors: a little under the values measured on 2026-12-11, so a regression fails the build.
        assertThat(all(results, "text").hit3()).isGreaterThanOrEqualTo(0.85);
        assertThat(all(results, "hashing vector").hit3()).isGreaterThanOrEqualTo(0.75);
        if (results.containsKey("minilm hybrid")) {
            Score vector = all(results, "minilm vector");
            Score hybrid = all(results, "minilm hybrid");
            assertThat(vector.hit3()).isGreaterThanOrEqualTo(0.85);
            assertThat(hybrid.hit3()).isGreaterThanOrEqualTo(0.88);
            assertThat(hybrid.mrr5()).isGreaterThanOrEqualTo(vector.mrr5());
            // The semantic model must beat the lexical baseline on paraphrases, which is why it exists.
            assertThat(results.get("minilm vector").byKind().get("paraphrase").hit3())
                .isGreaterThan(results.get("hashing vector").byKind().get("paraphrase").hit3());
        }
        if (results.containsKey("minilm hybrid + rerank")) {
            Score hybrid = all(results, "minilm hybrid");
            Score reranked = all(results, "minilm hybrid + rerank");
            // The reranker earns its latency only by putting the answer higher.
            assertThat(reranked.mrr5()).isGreaterThanOrEqualTo(hybrid.mrr5());
            assertThat(reranked.ndcg5()).isGreaterThanOrEqualTo(hybrid.ndcg5());
            ConfidenceScore c = results.get("minilm hybrid + rerank").confidence();
            // The cross-encoder must separate answerable from unanswerable better than raw similarity does.
            assertThat(c.auroc()).isGreaterThanOrEqualTo(0.80)
                .isGreaterThan(results.get("minilm hybrid").confidence().auroc());
            assertThat(c.refusedUnanswerable()).isGreaterThanOrEqualTo(0.55);
            assertThat(c.refusedAnswerable()).isLessThanOrEqualTo(0.10);
        }
    }

    /** Counts the time spent in the reranker, to report what the second stage costs. */
    static final class Timed implements Reranker {
        private final Reranker inner;
        long nanos;
        int calls;

        Timed(Reranker inner) {
            this.inner = inner;
        }

        @Override
        public List<Double> score(String question, List<String> passages) {
            long start = System.nanoTime();
            try {
                return inner.score(question, passages);
            } finally {
                nanos += System.nanoTime() - start;
                calls++;
            }
        }

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public String name() {
            return inner.name();
        }
    }

    private static Score all(Map<String, Result> results, String key) {
        return results.get(key).byKind().get("all");
    }

    private void evaluate(EmbeddingClient embedder, Reranker reranker, JsonNode spec, List<Question> questions,
                          List<String> unanswerable, Map<String, Result> results, List<Config> configs)
        throws Exception {
        Map<String, Long> lectureIds = new LinkedHashMap<>();
        for (JsonNode l : spec.get("lectures")) {
            Long id = jdbc.queryForObject("""
                INSERT INTO lecture (title, status, embedding_model) VALUES (?, 'READY', ?) RETURNING id
                """, Long.class, "eval: " + l.get("title").asString(), embedder.name());
            var chunks = chunker.chunk(TranscriptParser.parse(
                Files.readString(Path.of("samples", l.get("file").asString()))));
            store.insertAll(id, chunks, embedder.embed(chunks.stream().map(TranscriptChunker.Chunk::text).toList()));
            lectureIds.put(l.get("file").asString(), id);
        }
        try {
            List<Set<Long>> relevant = new ArrayList<>();
            for (Question q : questions) {
                relevant.add(new HashSet<>(jdbc.queryForList(
                    "SELECT id FROM lecture_chunk WHERE lecture_id = ? AND position(lower(?) in lower(content)) > 0",
                    Long.class, lectureIds.get(q.lecture()), q.expect())));
            }
            List<float[]> qv = embedder.embed(questions.stream().map(Question::q).toList());
            List<float[]> uv = embedder.embed(unanswerable);
            for (Config config : configs) {
                HybridRetriever retriever = config.rerank()
                    ? new HybridRetriever(store, embedder, reranker, 20) : new HybridRetriever(store, embedder);
                List<List<Boolean>> judged = new ArrayList<>();
                List<Double> answerableConfidence = new ArrayList<>();
                for (int i = 0; i < questions.size(); i++) {
                    List<Hit> hits = retriever.retrieve(questions.get(i).q(), qv.get(i), 5, lectureIds.values(),
                        config.mode());
                    Set<Long> rel = relevant.get(i);
                    assertThat(rel).as("labelled phrase not found: " + questions.get(i).expect()).isNotEmpty();
                    judged.add(hits.stream().map(h -> rel.contains(h.chunk().chunkId())).toList());
                    answerableConfidence.add(Confidence.of(hits).score());
                }
                List<Double> unanswerableConfidence = new ArrayList<>();
                for (int i = 0; i < unanswerable.size(); i++) {
                    List<Hit> hits = retriever.retrieve(unanswerable.get(i), uv.get(i), 5, lectureIds.values(),
                        config.mode());
                    unanswerableConfidence.add(Confidence.of(hits).score());
                }
                Map<String, Score> byKind = new LinkedHashMap<>();
                byKind.put("all", score(judged, relevant, questions, null));
                byKind.put("lexical", score(judged, relevant, questions, "lexical"));
                byKind.put("paraphrase", score(judged, relevant, questions, "paraphrase"));
                results.put(config.label(), new Result(byKind,
                    confidence(answerableConfidence, unanswerableConfidence, config.rerank())));
            }
        } finally {
            lectureIds.values().forEach(id -> jdbc.update("DELETE FROM lecture WHERE id = ?", id));
        }
    }

    /** @param judged for each question, whether each of its top 5 hits is relevant, in rank order */
    static Score score(List<List<Boolean>> judged, List<Set<Long>> relevant, List<Question> questions, String kind) {
        int n = 0;
        double hit1 = 0;
        double hit3 = 0;
        double mrr = 0;
        double p3 = 0;
        double r3 = 0;
        double ndcg = 0;
        for (int i = 0; i < judged.size(); i++) {
            if (kind != null && !kind.equals(questions.get(i).kind())) {
                continue;
            }
            n++;
            List<Boolean> rel = judged.get(i);
            int first = rel.indexOf(true) + 1; // 0 when none
            hit1 += first == 1 ? 1 : 0;
            hit3 += first >= 1 && first <= 3 ? 1 : 0;
            mrr += first >= 1 ? 1.0 / first : 0;
            long inTop3 = rel.stream().limit(3).filter(b -> b).count();
            p3 += inTop3 / 3.0;
            r3 += (double) inTop3 / relevant.get(i).size();
            double dcg = 0;
            for (int r = 0; r < rel.size(); r++) {
                dcg += rel.get(r) ? 1 / log2(r + 2) : 0;
            }
            double ideal = 0;
            for (int r = 0; r < Math.min(5, relevant.get(i).size()); r++) {
                ideal += 1 / log2(r + 2);
            }
            ndcg += dcg / ideal;
        }
        return new Score(hit1 / n, hit3 / n, mrr / n, p3 / n, r3 / n, ndcg / n, n);
    }

    private static double log2(double x) {
        return Math.log(x) / Math.log(2);
    }

    /**
     * AUROC by counting pairs: the chance that a random answerable question scores above a random unanswerable
     * one (ties count half). Refusal rates only where the application refuses, which is with a reranker.
     */
    static ConfidenceScore confidence(List<Double> answerable, List<Double> unanswerable, boolean refuses) {
        if (answerable.contains(null) || unanswerable.contains(null)) {
            return new ConfidenceScore(Double.NaN, Double.NaN, Double.NaN);
        }
        double wins = 0;
        for (double a : answerable) {
            for (double u : unanswerable) {
                wins += a > u ? 1 : a == u ? 0.5 : 0;
            }
        }
        double auroc = wins / (answerable.size() * unanswerable.size());
        if (!refuses) {
            return new ConfidenceScore(auroc, Double.NaN, Double.NaN);
        }
        double refusedU = unanswerable.stream().filter(c -> c < MIN_CONFIDENCE).count() / (double) unanswerable.size();
        double refusedA = answerable.stream().filter(c -> c < MIN_CONFIDENCE).count() / (double) answerable.size();
        return new ConfidenceScore(auroc, refusedU, refusedA);
    }

    private static String render(Map<String, Result> results, List<Question> questions, int unanswerable) {
        long lexical = questions.stream().filter(q -> q.kind().equals("lexical")).count();
        StringBuilder sb = new StringBuilder();
        sb.append(("Retrieval evaluation: %d answerable questions (%d lexical, %d paraphrase) and %d unanswerable, "
            + "6 lectures, top 5%n%n").formatted(questions.size(), lexical, questions.size() - lexical, unanswerable));
        sb.append("| Embedder / mode | Hit@1 | Hit@3 | MRR@5 | P@3 | R@3 | nDCG@5 | Hit@3 lexical | Hit@3 paraphrase "
            + "| Confidence AUROC | Refused at %s: unanswerable / answerable |%n".formatted(MIN_CONFIDENCE));
        sb.append("|---|---|---|---|---|---|---|---|---|---|---|\n");
        results.forEach((name, r) -> {
            Score s = r.byKind().get("all");
            ConfidenceScore c = r.confidence();
            sb.append("| %s | %.2f | %.2f | %.2f | %.2f | %.2f | %.2f | %.2f | %.2f | %s | %s |%n".formatted(name,
                s.hit1(), s.hit3(), s.mrr5(), s.p3(), s.r3(), s.ndcg5(), r.byKind().get("lexical").hit3(),
                r.byKind().get("paraphrase").hit3(), Double.isNaN(c.auroc()) ? "n/a" : "%.2f".formatted(c.auroc()),
                Double.isNaN(c.refusedUnanswerable()) ? "no refusal"
                    : "%.2f / %.2f".formatted(c.refusedUnanswerable(), c.refusedAnswerable())));
        });
        return sb.toString();
    }
}
