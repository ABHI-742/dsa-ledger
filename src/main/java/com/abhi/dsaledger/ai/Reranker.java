package com.abhi.dsaledger.ai;

import java.util.List;

/**
 * Second-stage ranking: reads the question and each candidate passage together and scores how well the
 * passage answers it. Slower than the first-stage searches, which compare precomputed vectors or index
 * entries, so it only sees their best few candidates.
 */
public interface Reranker {

    /** One score per passage, in the same order; higher is more relevant. Scores are logits, not probabilities. */
    List<Double> score(String question, List<String> passages);

    boolean enabled();

    String name();

    /** The default: no second stage, so the first-stage order stands. */
    Reranker NONE = new Reranker() {
        @Override
        public List<Double> score(String question, List<String> passages) {
            throw new UnsupportedOperationException("no reranker configured");
        }

        @Override
        public boolean enabled() {
            return false;
        }

        @Override
        public String name() {
            return "none";
        }
    };
}
