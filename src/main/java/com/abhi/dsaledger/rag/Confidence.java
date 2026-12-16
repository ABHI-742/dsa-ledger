package com.abhi.dsaledger.rag;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

import com.abhi.dsaledger.rag.HybridRetriever.Hit;

/**
 * How likely the retrieved passages are to answer the question, from the best one.
 *
 * <ul>
 *   <li>{@code reranker}: the cross-encoder read the question and passage together; its logit through a
 *       sigmoid is the model's own probability that the passage is relevant. This is the only basis the
 *       application can refuse on ({@code RAG_MIN_CONFIDENCE}, off by default), because only it was trained to
 *       tell relevant from irrelevant. It is sure of itself on direct questions but gives near-zero scores to
 *       some vague paraphrases that a lecture does answer; RetrievalEvalIntegrationTest measures both.</li>
 *   <li>{@code similarity}: without a reranker, the best cosine similarity. It orders passages well but its
 *       scale depends on the embedder, so it is reported and never used to refuse.</li>
 *   <li>{@code none}: full-text retrieval only, which gives no comparable score.</li>
 * </ul>
 *
 * @param score 0 to 1 for {@code reranker}, a cosine similarity for {@code similarity}, null for {@code none}
 * @param level high, medium or low for {@code reranker}; null otherwise
 */
public record Confidence(@Nullable Double score, @Nullable String level, String basis) {

    /** At or above this the best passage very likely answers the question. */
    static final double HIGH = 0.5;

    /** Below this, 12 of the 16 unanswerable eval questions fall, and 7 of the 33 answerable ones. */
    static final double LOW = 0.05;

    public static final Confidence NONE = new Confidence(null, null, "none");

    public static Confidence of(List<Hit> hits) {
        return from(hits.stream().map(Hit::rerankScore).toList(), hits.stream().map(Hit::similarity).toList());
    }

    public static Confidence ofSources(List<LectureService.Source> sources) {
        return from(sources.stream().map(LectureService.Source::rerankScore).toList(),
            sources.stream().map(LectureService.Source::similarity).toList());
    }

    private static Confidence from(List<Double> rerankScores, List<Double> similarities) {
        Double bestLogit = rerankScores.stream().filter(Objects::nonNull).max(Double::compare).orElse(null);
        if (bestLogit != null) {
            double p = sigmoid(bestLogit);
            return new Confidence(round(p), p >= HIGH ? "high" : p >= LOW ? "medium" : "low",
                "reranker");
        }
        Double bestSimilarity = similarities.stream().filter(Objects::nonNull).max(Double::compare).orElse(null);
        return bestSimilarity == null ? NONE : new Confidence(round(bestSimilarity), null, "similarity");
    }

    /**
     * True when the passages should not be used: only ever on the reranker's judgement, and never with a
     * threshold of 0 (the default).
     */
    public boolean belowThreshold(double minConfidence) {
        return minConfidence > 0 && "reranker".equals(basis) && score != null && score < minConfidence;
    }

    static double sigmoid(double x) {
        return 1 / (1 + Math.exp(-x));
    }

    private static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }
}
