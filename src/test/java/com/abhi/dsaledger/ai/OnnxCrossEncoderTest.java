package com.abhi.dsaledger.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class OnnxCrossEncoderTest {

    private static OnnxCrossEncoder reranker;

    @BeforeAll
    static void load() {
        reranker = new OnnxCrossEncoder(ModelFiles.requireRerankerOrSkip(), 512, 0);
    }

    @AfterAll
    static void close() throws Exception {
        if (reranker != null) {
            reranker.destroy();
        }
    }

    /**
     * The example on the model card, with the scores the Python sentence-transformers library gives for it.
     * Matching them checks the tokenizer, the segment ids and the output read together.
     */
    @Test
    void matchesTheReferenceImplementation() {
        List<Double> s = reranker.score("How many people live in Berlin?", List.of(
            "Berlin had a population of 3,520,031 registered inhabitants in an area of 891.82 square kilometers.",
            "Berlin is well known for its museums."));
        assertThat(s.get(0)).isCloseTo(8.61, within(0.05));
        assertThat(s.get(1)).isCloseTo(-4.32, within(0.05));
    }

    @Test
    void ranksTheAnsweringPassageFirst() {
        List<Double> s = reranker.score("How should I compute mid to avoid overflow?", List.of(
            "A heap keeps the smallest element at the root, so peeking is constant time.",
            "Writing low plus high divided by two can overflow, so compute low plus (high minus low) over two.",
            "Breadth-first search visits nodes level by level using a queue."));
        assertThat(s.get(1)).isGreaterThan(s.get(0)).isGreaterThan(s.get(2));
        assertThat(s.get(1) - Math.max(s.get(0), s.get(2))).as("margin").isGreaterThan(3);
    }

    @Test
    void scoresBatchesLikeSinglePairs() {
        String q = "what is a sliding window";
        List<String> passages = java.util.stream.IntStream.range(0, 20)
            .mapToObj(i -> "Passage number " + i + " talks about windows that slide over an array.").toList();
        List<Double> batched = reranker.score(q, passages);
        assertThat(batched).hasSize(20);
        assertThat(batched.get(17)).isCloseTo(reranker.score(q, List.of(passages.get(17))).get(0), within(1e-3));
    }
}
