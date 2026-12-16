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

import com.abhi.dsaledger.jobs.Job;
import com.abhi.dsaledger.rag.LectureService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/** Ingests the two sample transcripts into pgvector and asks questions with the offline embedder and no LLM. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LectureRagIntegrationTest extends IntegrationTestBase {

    private long binarySearchId;
    private long graphsId;
    private String user;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    LectureService lectureService;

    /**
     * The database is shared by every test class, and other classes index the same sample transcripts. Identical
     * chunks tie in ranking, so a lecture left behind could outrank another class's copy: remove ours.
     */
    @AfterAll
    void removeLectures() {
        jdbc.update("DELETE FROM lecture WHERE id IN (?, ?)", binarySearchId, graphsId);
    }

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
            .andExpect(status().isAccepted()));
        binarySearchId = r1.get("lectureId").asLong();
        assertThat(r1.get("status").asString()).isEqualTo("PROCESSING");
        mvc.perform(get("/api/lectures"))
            .andExpect(jsonPath("$[?(@.id==" + binarySearchId + ")].status").value("PROCESSING"))
            .andExpect(jsonPath("$[?(@.id==" + binarySearchId + ")].chunks").value(0));

        Job job = awaitJob(r1.get("jobId").asLong());
        assertThat(job.status()).isEqualTo("DONE");
        assertThat(job.attempts()).isEqualTo(1);
        assertThat(job.result().get("cues").asInt()).isEqualTo(11);
        assertThat(job.result().get("chunks").asInt()).isGreaterThan(1);
        assertThat(job.result().get("embedding").asString()).isEqualTo("hashing");
        mvc.perform(get("/api/lectures"))
            .andExpect(jsonPath("$[?(@.id==" + binarySearchId + ")].status").value("READY"))
            .andExpect(jsonPath("$[?(@.id==" + binarySearchId + ")].embeddingModel").value("hashing"));

        JsonNode r2 = body(mvc.perform(jsonBody(auth(post("/api/admin/lectures"), admin), Map.of(
            "title", "Graph traversal", "topics", List.of("graph", "bfs", "dfs"),
            "transcript", Files.readString(Path.of("samples", "graph-traversal.srt")))))
            .andExpect(status().isAccepted()));
        graphsId = r2.get("lectureId").asLong();
        awaitJob(r2.get("jobId").asLong());
    }

    @Test
    void retrievesTheRightLectureAndTimestampForAQuestion() throws Exception {
        JsonNode answer = body(mvc.perform(jsonBody(auth(post("/api/lectures/ask"), user),
                Map.of("question", "Why does binary search run in logarithmic time?")))
            .andExpect(status().isOk()));
        assertThat(answer.get("mode").asString()).isEqualTo("extractive");
        assertThat(answer.get("provider").asString()).isEqualTo("none");
        JsonNode top = answer.get("sources").get(0);
        assertThat(top.get("lectureId").asLong()).isEqualTo(binarySearchId);
        assertThat(top.get("excerpt").asString()).contains("logarithmic time");
        assertThat(top.get("link").asString()).startsWith("https://www.youtube.com/watch?v=sample-bs&t=");
        assertThat(answer.get("answer").asString()).contains("logarithmic time").contains("[S1]");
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
    void emptyTranscriptIsRejectedBeforeAnyJobIsQueued() throws Exception {
        mvc.perform(jsonBody(auth(post("/api/admin/lectures"), adminToken()), Map.of(
                "title", "Empty", "topics", List.of(), "transcript", "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\n\n")))
            .andExpect(status().isBadRequest());
    }

    @Test
    void reindexRebuildsStaleLecturesAndSkipsOnesWithoutATranscript() throws Exception {
        String admin = adminToken();
        JsonNode r = body(mvc.perform(jsonBody(auth(post("/api/admin/lectures"), admin), Map.of(
            "title", "Heaps", "topics", List.of("heap"),
            "transcript", Files.readString(Path.of("samples", "heaps.srt"))))));
        long stale = r.get("lectureId").asLong();
        awaitJob(r.get("jobId").asLong());
        jdbc.update("UPDATE lecture SET embedding_model = 'some-older-model' WHERE id = ?", stale);
        // A lecture from before transcripts were stored: it has a model but nothing to rebuild from.
        Long legacy = jdbc.queryForObject("INSERT INTO lecture (title, status, embedding_model) "
            + "VALUES ('Legacy', 'READY', 'some-older-model') RETURNING id", Long.class);

        JsonNode re = body(mvc.perform(auth(post("/api/admin/lectures/reindex"), admin)).andExpect(status().isAccepted()));
        assertThat(re.get("embeddingModel").asString()).isEqualTo("hashing");
        assertThat(re.get("queued").toString()).contains(String.valueOf(stale))
            .doesNotContain(String.valueOf(binarySearchId)).doesNotContain(String.valueOf(graphsId));
        assertThat(re.get("skippedNoTranscript").toString()).contains(String.valueOf(legacy));

        jobWorker.runDueNow();
        mvc.perform(get("/api/lectures"))
            .andExpect(jsonPath("$[?(@.id==" + stale + ")].embeddingModel").value("hashing"))
            .andExpect(jsonPath("$[?(@.id==" + legacy + ")].status").value("READY"));

        // If a later re-index is given up on, the lecture keeps serving its existing chunks.
        lectureService.markFailed(stale, "embedding API down");
        mvc.perform(get("/api/lectures"))
            .andExpect(jsonPath("$[?(@.id==" + stale + ")].status").value("READY"))
            .andExpect(jsonPath("$[?(@.id==" + stale + ")].error").value("embedding API down"));
        jdbc.update("DELETE FROM lecture WHERE id IN (?, ?)", stale, legacy);
    }

    @Test
    void indexJobForADeletedLectureDiesWithoutRetrying() throws Exception {
        String admin = adminToken();
        JsonNode r = body(mvc.perform(jsonBody(auth(post("/api/admin/lectures"), admin), Map.of(
            "title", "Gone", "topics", List.of(), "transcript", "[0:05] short lived words"))));
        mvc.perform(auth(delete("/api/admin/lectures/" + r.get("lectureId").asLong()), admin))
            .andExpect(status().isNoContent());
        Job job = awaitJob(r.get("jobId").asLong());
        assertThat(job.status()).isEqualTo("DEAD");
        assertThat(job.attempts()).isEqualTo(1);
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
