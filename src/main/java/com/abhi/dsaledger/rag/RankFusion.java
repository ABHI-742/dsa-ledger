package com.abhi.dsaledger.rag;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reciprocal Rank Fusion (Cormack, Clarke and Buettcher, SIGIR 2009): score(d) = sum over rankings of
 * 1 / (k + rank(d)), ranks starting at 1. It needs only ranks, not scores, so it can merge a cosine
 * distance ranking with a ts_rank ranking whose scores live on unrelated scales. k = 60 is the paper's
 * value and damps the influence of any single list's top position.
 */
public final class RankFusion {

    public record Fused(long id, double score) {
    }

    public static final int DEFAULT_K = 60;

    private RankFusion() {
    }

    /** Each ranking is a list of ids, best first. Ties in the fused score keep first-seen order. */
    public static List<Fused> fuse(List<List<Long>> rankings, int k) {
        Map<Long, Double> scores = new LinkedHashMap<>();
        for (List<Long> ranking : rankings) {
            for (int i = 0; i < ranking.size(); i++) {
                scores.merge(ranking.get(i), 1.0 / (k + i + 1), Double::sum);
            }
        }
        List<Fused> out = new ArrayList<>(scores.size());
        scores.forEach((id, s) -> out.add(new Fused(id, s)));
        out.sort(Comparator.comparingDouble(Fused::score).reversed());
        return out;
    }
}
