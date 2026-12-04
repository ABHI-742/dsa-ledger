package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/** Ingests the two sample transcripts into pgvector and asks questions with the offline embedder and no LLM. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LectureRagIntegrationTest extends IntegrationTestBase {

    private long binarySearchId;
    private long graphsId;
    private String user;

    @BeforeAll
    void ingest() throws Exception {
        String admin = adminToken();
        user = newUser("learner");

        Map<String, Object> bs = Map.of("title", "Binary search in depth",
            "videoUrl", "https://www.youtube.com/watch?v=sample-bs",
            "topics", List.of("binary-search"),
            "transcript", Files.readString(Path.of("samples", "binary-search.vtt")));
        mvc.perform(jsonBody(auth(post("/api/admin/lectures"), user), bs)).andExpect(status().isForbidden());
        JsonNode r1 = body(mvc.perform(jsonBody(auth(post("/api/admin/lectures"), admin), bs))
            .andExpect(status().isCreated()));
        binarySearchId = r1.get("lectureId").asLong();
        assertThat(r1.get("cues").asInt()).isEqualTo(11);
        assertThat(r1.get("chunks").asInt()).isGreaterThan(1);
        assertThat(r1.get("embedding").asText()).isEqualTo("hashing");

        JsonNode r2 = body(mvc.perform(jsonBody(auth(post("/api/admin/lectures"), admin), Map.of(
            "title", "Graph traversal", "topics", List.of("graph", "bfs", "dfs"),
            "transcript", Files.readString(Path.of("samples", "graph-traversal.srt")))))
            .andExpect(status().isCreated()));
        graphsId = r2.get("lectureId").asLong();
    }

    @Test
    void retrievesTheRightLectureAndTimestampForAQuestion() throws Exception {
        JsonNode answer = body(mvc.perform(jsonBody(auth(post("/api/lectures/ask"), user),
                Map.of("question", "Why does binary search run in logarithmic time?")))
            .andExpect(status().isOk()));
        assertThat(answer.get("mode").asText()).isEqualTo("extractive");
        assertThat(answer.get("provider").asText()).isEqualTo("none");
        JsonNode top = answer.get("sources").get(0);
        assertThat(top.get("lectureId").asLong()).isEqualTo(binarySearchId);
        assertThat(top.get("excerpt").asText()).contains("logarithmic time");
        assertThat(top.get("link").asText()).startsWith("https://www.youtube.com/watch?v=sample-bs&t=");
        assertThat(answer.get("answer").asText()).contains("logarithmic time").contains("[S1]");
    }

    @Test
    void graphQuestionPrefersTheGraphLecture() throws Exception {
        JsonNode answer = body(mvc.perform(jsonBody(auth(post("/api/lectures/ask"), user),
            Map.of("question", "How do I detect a cycle with a visited set in a graph?", "topK", 2))));
        assertThat(answer.get("sources")).hasSize(2);
        assertThat(answer.get("sources").get(0).get("lectureId").asLong()).isEqualTo(graphsId);
        assertThat(answer.get("sources").get(0).get("link").isNull()).isTrue(); // no video URL for this one
    }

    @Test
    void lectureFilterLimitsSources() throws Exception {
        JsonNode answer = body(mvc.perform(jsonBody(auth(post("/api/lectures/ask"), user),
            Map.of("question", "queue and neighbours", "lectureId", binarySearchId))));
        for (JsonNode s : answer.get("sources")) {
            assertThat(s.get("lectureId").asLong()).isEqualTo(binarySearchId);
        }
        mvc.perform(jsonBody(auth(post("/api/lectures/ask"), user), Map.of("question", "x y z", "lectureId", 999999)))
            .andExpect(status().isNotFound());
    }

    @Test
    void rejectsQuestionsWithNothingToSearchAndAnonymousCallers() throws Exception {
        mvc.perform(jsonBody(auth(post("/api/lectures/ask"), user), Map.of("question", "what is the")))
            .andExpect(status().isBadRequest());
        mvc.perform(jsonBody(post("/api/lectures/ask"), Map.of("question", "binary search")))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void lecturesAreListedAndSuggestedForWeakTopics() throws Exception {
        mvc.perform(get("/api/lectures")).andExpect(status().isOk())
            .andExpect(jsonPath("$[?(@.title=='Graph traversal')].topics[0]").value("bfs"));
        // A new user's weakest topics are the biggest ones in the seed catalog, binary-search among them,
        // so the binary search lecture is suggested and the graph one is not.
        String fresh = newUser("weak");
        JsonNode insights = body(mvc.perform(auth(get("/api/me/insights"), fresh)));
        assertThat(insights.get("report").get("weakestTopics").toString()).contains("binary-search");
        assertThat(insights.get("lectures").toString()).contains("Binary search in depth")
            .doesNotContain("Graph traversal");
    }

    @Test
    void adminCanDeleteALecture() throws Exception {
        String admin = adminToken();
        JsonNode r = body(mvc.perform(jsonBody(auth(post("/api/admin/lectures"), admin), Map.of(
            "title", "Temp", "topics", List.of(), "transcript", "[0:05] temporary words here"))));
        long id = r.get("lectureId").asLong();
        mvc.perform(auth(delete("/api/admin/lectures/" + id), admin)).andExpect(status().isNoContent());
        mvc.perform(auth(delete("/api/admin/lectures/" + id), admin)).andExpect(status().isNotFound());
    }
}
