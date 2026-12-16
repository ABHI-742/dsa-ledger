package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.abhi.dsaledger.ai.Reranker;
import com.abhi.dsaledger.rag.Groundedness;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

/**
 * With a reranker and RAG_MIN_CONFIDENCE set, a question whose best passage the reranker judges irrelevant is
 * answered as not covered, with the passages it found, and no answer is written from them. The reranker here is a
 * stand-in scoring word overlap, so the test does not need the model files.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(LectureRefusalIntegrationTest.OverlapReranker.class)
@TestPropertySource(properties = "dsaledger.rag.min-confidence=0.2")
class LectureRefusalIntegrationTest extends IntegrationTestBase {

    @TestConfiguration
    static class OverlapReranker {
        @Bean
        @Primary
        Reranker overlapReranker() {
            return new Reranker() {
                @Override
                public List<Double> score(String question, List<String> passages) {
                    Set<String> q = Groundedness.contentWords(question);
                    return passages.stream().map(p -> {
                        Set<String> words = Groundedness.contentWords(p);
                        double share = q.stream().filter(words::contains).count() / (double) q.size();
                        return 10 * share - 5; // all words: 0.99; none: 0.007
                    }).toList();
                }

                @Override
                public boolean enabled() {
                    return true;
                }

                @Override
                public String name() {
                    return "overlap";
                }
            };
        }
    }

    @Autowired
    JdbcTemplate jdbc;

    private String user;
    private long lectureId;

    /**
     * The database is shared by every test class, and other classes index the same sample transcripts. Identical
     * chunks tie in ranking, so a lecture left behind could outrank another class's copy: remove ours.
     */
    @AfterAll
    void removeLectures() {
        jdbc.update("DELETE FROM lecture WHERE id = ?", lectureId);
    }

    @BeforeAll
    void ingest() throws Exception {
        JsonNode r = body(mvc.perform(jsonBody(auth(post("/api/admin/lectures"), adminToken()), Map.of(
                "title", "Refusal test: binary search", "topics", List.of("binary-search"),
                "transcript", Files.readString(Path.of("samples", "binary-search.vtt")))))
            .andExpect(status().isAccepted()));
        awaitJob(r.get("jobId").asLong());
        lectureId = r.get("lectureId").asLong();
        user = newUser("refusal");
    }

    private JsonNode ask(String question) throws Exception {
        return body(mvc.perform(jsonBody(auth(post("/api/lectures/ask"), user), Map.of("question", question)))
            .andExpect(status().isOk()));
    }

    @Test
    void aQuestionTheLecturesAnswerIsAnsweredWithHighConfidence() throws Exception {
        JsonNode a = ask("why does binary search halving run in logarithmic time");
        assertThat(a.get("mode").asString()).isEqualTo("extractive");
        assertThat(a.get("confidence").get("basis").asString()).isEqualTo("reranker");
        assertThat(a.get("confidence").get("level").asString()).isEqualTo("high");
        assertThat(a.get("citations").get("outcome").asString()).isEqualTo("ok");
        assertThat(a.get("sources").get(0).get("rerankScore").isNumber()).isTrue();
    }

    @Test
    void aQuestionNoPassageAnswersIsRefusedWithWhatWasFound() throws Exception {
        JsonNode a = ask("how does a segment tree answer range sum queries");
        assertThat(a.get("mode").asString()).isEqualTo("not_covered");
        assertThat(a.get("answer").asString()).startsWith("The lectures do not seem to cover this");
        assertThat(a.get("confidence").get("level").asString()).isEqualTo("low");
        assertThat(a.get("confidence").get("score").asDouble()).isLessThan(0.2);
        assertThat(a.get("sources")).isNotEmpty();
        assertThat(a.get("citations").isNull()).isTrue();
    }
}
