package com.abhi.dsaledger.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Runs the real MiniLM model. Checks properties of the embeddings rather than exact floats. */
class OnnxEmbeddingClientTest {

    private static OnnxEmbeddingClient model;

    @BeforeAll
    static void load() {
        model = new OnnxEmbeddingClient(ModelFiles.requireOrSkip(), 256, 0, 384);
    }

    @AfterAll
    static void close() throws Exception {
        if (model != null) {
            model.destroy();
        }
    }

    private static double cos(float[] a, float[] b) {
        double d = 0;
        for (int i = 0; i < a.length; i++) {
            d += a[i] * b[i];
        }
        return d;
    }

    @Test
    void unitLengthAndBatchingDoesNotChangeResults() {
        List<float[]> batch = model.embed(List.of("short", "a much longer sentence about heaps and priority queues"));
        float[] alone = model.embed(List.of("short")).get(0);
        assertThat(cos(batch.get(0), batch.get(0))).isCloseTo(1.0, within(1e-4));
        // Padding in a batch must not leak into the pooled vector.
        assertThat(cos(batch.get(0), alone)).isCloseTo(1.0, within(1e-4));
    }

    @Test
    void capturesMeaningWithoutSharedWords() {
        List<float[]> v = model.embed(List.of(
            "BFS",
            "breadth-first search explores a graph level by level",
            "the knapsack problem uses dynamic programming"));
        // The lexical embedder cannot see this: "BFS" shares no word with either sentence.
        assertThat(cos(v.get(0), v.get(1))).isGreaterThan(cos(v.get(0), v.get(2)));

        List<float[]> w = model.embed(List.of(
            "how do I stop my loop from running forever on a cyclic graph",
            "Always keep a visited set. Without it, a cycle makes the traversal loop forever.",
            "Binary search halves the search space at every step."));
        assertThat(cos(w.get(0), w.get(1))).isGreaterThan(cos(w.get(0), w.get(2)) + 0.1);
    }

    @Test
    void meanPoolingIgnoresMaskedTokens() {
        float[][] tokens = {{1, 0}, {0, 1}, {100, 100}};
        float[] v = OnnxEmbeddingClient.meanPoolNormalised(tokens, new long[] {1, 1, 0});
        assertThat(v[0]).isCloseTo((float) Math.sqrt(0.5), within(1e-6f));
        assertThat(v[1]).isCloseTo((float) Math.sqrt(0.5), within(1e-6f));
    }
}
