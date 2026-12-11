package com.abhi.dsaledger.rag;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import com.abhi.dsaledger.ai.HashingEmbeddingClient;
import org.junit.jupiter.api.Test;

class GroundednessTest {

    private static final List<String> PASSAGES = List.of(
        "We keep two pointers, low and high. Each step halves the search space. That halving is why binary search "
            + "runs in logarithmic time, O of log n, instead of the linear time of a scan.",
        "A classic bug is computing mid as low plus high divided by two, which can overflow.");

    private final Groundedness judge = LectureService.groundedness(new HashingEmbeddingClient(384));

    @Test
    void claimsThePassagesMakeAreSupported() {
        Groundedness.Result r = judge.score("Each step halves the search space [S1]. That halving is why binary "
            + "search runs in logarithmic time [S1].", PASSAGES);
        assertThat(r.score()).isEqualTo(1.0);
        assertThat(r.claims()).isEqualTo(2);
        assertThat(r.unsupported()).isEmpty();
    }

    @Test
    void anInventedClaimIsListedAsUnsupported() {
        String invented = "John Mauchly first described binary search at the Moore School in 1946.";
        Groundedness.Result r = judge.score("Each step halves the search space [S1]. " + invented + " [S2]",
            PASSAGES);
        assertThat(r.score()).isEqualTo(0.5);
        assertThat(r.unsupported()).containsExactly(invented);
    }

    @Test
    void anAnswerWithNothingToCheckHasNoScore() {
        assertThat(judge.score("Yes [S1].", PASSAGES)).isEqualTo(Groundedness.Result.NONE);
        assertThat(judge.score("Each step halves the search space.", List.of())).isEqualTo(Groundedness.Result.NONE);
    }

    @Test
    void claimsAreSentencesWithoutCitationsAndPassagesAddNeighbouringPairs() {
        assertThat(Groundedness.claims("Halving gives log n time [S1]. Ok. Overflow is a classic bug [S2]."))
            .containsExactly("Halving gives log n time .", "Overflow is a classic bug .");
        assertThat(Groundedness.units(List.of("One a. Two b. Three c.")))
            .containsExactly("One a.", "One a. Two b.", "Two b.", "Two b. Three c.", "Three c.");
        assertThat(Groundedness.contentWords("The heaps use 2 arrays and a class"))
            .containsExactlyInAnyOrder("heap", "2", "array", "class");
    }
}
