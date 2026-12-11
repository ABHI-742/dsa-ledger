package com.abhi.dsaledger.rag;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import com.abhi.dsaledger.rag.LectureService.Source;
import org.junit.jupiter.api.Test;

class CitationsTest {

    private static final List<Source> FOUR = List.of(source(1), source(2), source(3), source(4));

    private static Source source(int n) {
        return new Source(n, 1, "Lecture", 0, "0:00", null, 0.5, 0.5, 1, 1, null, "text");
    }

    @Test
    void citationsThatExistAreOk() {
        Citations c = Citations.check("Halving gives log n [S1]. Overflow is the classic bug [S3, S1].", FOUR);
        assertThat(c.outcome()).isEqualTo("ok");
        assertThat(c.cited()).containsExactly(1, 3);
        assertThat(c.unknown()).isEmpty();
    }

    @Test
    void aCitationOfAPassageThatWasNeverGivenIsFlagged() {
        Citations c = Citations.check("It is logarithmic [S2][S7]. Also [S1, 9].", FOUR);
        assertThat(c.outcome()).isEqualTo("unknown_source");
        assertThat(c.cited()).containsExactly(1, 2);
        assertThat(c.unknown()).containsExactly(7, 9);
    }

    @Test
    void anAnswerWithoutCitationsIsNone() {
        assertThat(Citations.check("Binary search halves the range each step.", FOUR).outcome()).isEqualTo("none");
        assertThat(Citations.check(null, FOUR).outcome()).isEqualTo("none");
        // Brackets that are not passage references do not count.
        assertThat(Citations.check("Use a[i] and [1, 2].", FOUR).outcome()).isEqualTo("none");
    }

    @Test
    void stripRemovesOnlyCitationBrackets() {
        assertThat(Citations.strip("Halves [S1, S2] the range a[i] [S3].")).isEqualTo("Halves  the range a[i] .");
    }
}
