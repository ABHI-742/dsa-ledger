package com.abhi.dsaledger.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.List;

import org.junit.jupiter.api.Test;

class HashingEmbeddingClientTest {

    private final HashingEmbeddingClient embedder = new HashingEmbeddingClient(384);

    private static double cosine(float[] a, float[] b) {
        double dot = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
        }
        return dot;
    }

    @Test
    void vectorsAreUnitLengthAndDeterministic() {
        float[] a = embedder.embedOne("Binary search halves the search space");
        float[] b = embedder.embedOne("Binary search halves the search space");
        assertThat(a).hasSize(384);
        assertThat(cosine(a, a)).isCloseTo(1.0, within(1e-5));
        assertThat(a).containsExactly(b);
    }

    @Test
    void relatedTextScoresHigherThanUnrelated() {
        List<float[]> v = embedder.embed(List.of(
            "why does binary search run in logarithmic time",
            "Each step of binary search halves the search space, so it runs in logarithmic time.",
            "Breadth first search uses a queue and visits nodes level by level."));
        assertThat(cosine(v.get(0), v.get(1))).isGreaterThan(cosine(v.get(0), v.get(2)) + 0.2);
    }

    @Test
    void stopWordsOnlyGiveAZeroVector() {
        float[] v = embedder.embedOne("what is the and of");
        for (float x : v) {
            assertThat(x).isZero();
        }
    }

    @Test
    void stemmingFoldsSimpleSuffixes() {
        assertThat(HashingEmbeddingClient.tokens("Arrays sorted sorting class"))
            .containsExactly("array", "sort", "sort", "class");
    }
}
