package com.abhi.dsaledger.rag;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RagCacheTest {

    @Test
    void vectorsSurviveTheRoundTripExactly() {
        float[] v = {0.25f, -1f, 3.1415927f, Float.MIN_VALUE};
        assertThat(RagCache.decode(RagCache.encode(v))).containsExactly(v);
    }

    @Test
    void keyPartsCannotRunTogether() {
        assertThat(RagCache.hash("ab", "c")).isNotEqualTo(RagCache.hash("a", "bc"));
        assertThat(RagCache.hash("a", "b")).isEqualTo(RagCache.hash("a", "b")).hasSize(64);
    }

    @Test
    void questionsDifferingOnlyInCaseOrSpacingShareAKey() {
        assertThat(RagCache.normalise("  Why is   Binary search\tFAST? ")).isEqualTo("why is binary search fast?");
    }

    @Test
    void chunkHashesAndVectorLiteralsMatchWhatPostgresStores() {
        assertThat(ChunkStore.sha256("abc"))
            .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(ChunkStore.parse(ChunkStore.literal(new float[] {0.5f, -0.25f}))).containsExactly(0.5f, -0.25f);
    }
}
