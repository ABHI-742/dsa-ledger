package com.abhi.dsaledger.rag;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import com.abhi.dsaledger.rag.LectureService.Source;
import org.junit.jupiter.api.Test;

class LectureServiceTest {

    private static Source source(int n, String excerpt) {
        return new Source(n, 1, "Lecture", 30, "0:30", null, 0.5, 0.5, 1, 1, null, excerpt);
    }

    @Test
    void extractiveAnswerPicksTheSentencesClosestToTheQuestionInSourceOrder() {
        List<Source> sources = List.of(
            source(1, "Binary search works on a sorted array. Each step halves the search space."),
            source(2, "That halving is why binary search runs in logarithmic time. Graphs are different."));
        String answer = LectureService.extractive("why does binary search run in logarithmic time", sources);
        assertThat(answer).startsWith("No language model is configured")
            .contains("That halving is why binary search runs in logarithmic time. [S2]")
            .doesNotContain("Graphs are different");
    }

    @Test
    void repeatedSentencesFromOverlappingChunksAppearOnce() {
        List<Source> sources = List.of(source(1, "Keep a visited set."), source(2, "Keep a visited set."));
        String answer = LectureService.extractive("visited set", sources);
        assertThat(answer.split("Keep a visited set", -1)).hasSize(2);
    }

    @Test
    void promptNumbersSourcesWithTitleAndTimestamp() {
        String prompt = LectureService.prompt("q?", List.of(source(1, "text one")));
        assertThat(prompt).contains("[S1 | Lecture | 0:30]\ntext one").endsWith("Question: q?");
    }

    @Test
    void linksJumpToTheTimestamp() {
        assertThat(LectureService.link("https://www.youtube.com/watch?v=abc", 75))
            .isEqualTo("https://www.youtube.com/watch?v=abc&t=75s");
        assertThat(LectureService.link("https://youtu.be/abc", 75)).isEqualTo("https://youtu.be/abc?t=75s");
        assertThat(LectureService.link("https://media.example/lec.mp4", 75)).isEqualTo("https://media.example/lec.mp4#t=75");
        assertThat(LectureService.link(null, 75)).isNull();
        assertThat(LectureService.link("javascript:alert(1)//youtu.be/", 75)).as("never a script link").isNull();
    }
}
