package com.abhi.dsaledger.rag;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import com.abhi.dsaledger.rag.LectureService.Source;
import org.junit.jupiter.api.Test;

class ConfidenceTest {

    private static Source source(Double similarity, Double rerank) {
        return new Source(1, 1, "Lecture", 0, "0:00", null, 0.5, similarity, 1, 1, rerank, "text");
    }

    @Test
    void theRerankersBestLogitBecomesAProbabilityWithALevel() {
        Confidence high = Confidence.ofSources(List.of(source(0.4, -3.0), source(0.3, 4.0)));
        assertThat(high.basis()).isEqualTo("reranker");
        assertThat(high.score()).isEqualTo(0.982);
        assertThat(high.level()).isEqualTo("high");
        assertThat(Confidence.ofSources(List.of(source(0.9, -1.0))).level()).isEqualTo("medium");
        assertThat(Confidence.ofSources(List.of(source(0.9, -6.0))).level()).isEqualTo("low");
    }

    @Test
    void withoutARerankerTheBestSimilarityIsReportedWithoutALevel() {
        Confidence c = Confidence.ofSources(List.of(source(0.41, null), source(0.72, null)));
        assertThat(c.basis()).isEqualTo("similarity");
        assertThat(c.score()).isEqualTo(0.72);
        assertThat(c.level()).isNull();
        assertThat(Confidence.ofSources(List.of(source(null, null)))).isEqualTo(Confidence.NONE);
        assertThat(Confidence.ofSources(List.of())).isEqualTo(Confidence.NONE);
    }

    @Test
    void onlyTheRerankerCanRefuseAndOnlyWithAThreshold() {
        Confidence low = Confidence.ofSources(List.of(source(0.1, -8.0)));
        assertThat(low.belowThreshold(0.01)).isTrue();
        assertThat(low.belowThreshold(0)).isFalse(); // the default: refusal off
        assertThat(Confidence.ofSources(List.of(source(0.01, null))).belowThreshold(0.5)).isFalse();
    }
}
