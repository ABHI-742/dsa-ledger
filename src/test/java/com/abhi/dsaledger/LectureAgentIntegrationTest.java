package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import com.abhi.dsaledger.ai.Chat;
import com.abhi.dsaledger.ai.LlmClient;
import com.abhi.dsaledger.ai.ObservedLlmClient;
import com.abhi.dsaledger.rag.LectureService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

/**
 * The tool-calling lecture assistant end to end, against a scripted model: each test queues the replies the
 * "model" gives, and the real loop, tools, database, caches and metrics run. No LLM API is called.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(LectureAgentIntegrationTest.ScriptedModel.class)
// A short budget so the time-budget test is quick; every other question here finishes well within it.
@TestPropertySource(properties = "dsaledger.agent.time-budget=PT2S")
class LectureAgentIntegrationTest extends IntegrationTestBase {

    /** A model whose replies the test scripts; every request it receives is kept for assertions. */
    static class Scripted implements LlmClient {
        final Deque<Function<Chat.Request, Chat.Reply>> replies = new ArrayDeque<>();
        final List<Chat.Request> requests = new CopyOnWriteArrayList<>();

        @Override
        public boolean enabled() {
            return true;
        }

        @Override
        public boolean supportsTools() {
            return true;
        }

        @Override
        public String name() {
            return "scripted";
        }

        @Override
        public Chat.Reply chat(Chat.Request request) {
            requests.add(request);
            Function<Chat.Request, Chat.Reply> next = replies.poll();
            if (next == null) {
                throw new IllegalStateException("script ran out of replies");
            }
            return next.apply(request);
        }
    }

    static final Scripted MODEL = new Scripted();

    @TestConfiguration
    static class ScriptedModel {
        @Bean
        @Primary
        LlmClient scriptedLlm(ObservationRegistry observations, MeterRegistry meters) {
            return new ObservedLlmClient(MODEL, observations, meters);
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    LectureService lectureService;

    @Autowired
    JdbcTemplate jdbc;

    private String admin;
    private long binarySearchId;
    private long graphsId;
    private String user;

    @BeforeAll
    void ingest() throws Exception {
        admin = adminToken();
        user = newUser("agent");
        binarySearchId = add(admin, "Agent test: binary search", "binary-search", "binary-search.vtt");
        graphsId = add(admin, "Agent test: graph traversal", "graph", "graph-traversal.srt");
    }

    /**
     * The database is shared by every test class, and other classes index the same sample transcripts. Identical
     * chunks tie in ranking, so a lecture left behind could outrank another class's copy: remove ours.
     */
    @AfterAll
    void removeLectures() {
        jdbc.update("DELETE FROM lecture WHERE id IN (?, ?)", binarySearchId, graphsId);
    }

    private long add(String admin, String title, String topic, String file) throws Exception {
        JsonNode r = body(mvc.perform(jsonBody(auth(post("/api/admin/lectures"), admin), Map.of(
            "title", title, "topics", List.of(topic), "transcript", Files.readString(Path.of("samples", file)))))
            .andExpect(status().isAccepted()));
        awaitJob(r.get("jobId").asLong());
        return r.get("lectureId").asLong();
    }

    @BeforeEach
    void resetScript() {
        MODEL.replies.clear();
        MODEL.requests.clear();
    }

    private static Function<Chat.Request, Chat.Reply> call(String tool, String argsJson) {
        return req -> {
            try {
                return new Chat.Reply("", List.of(new Chat.ToolCall("call-" + req.messages().size(), tool,
                    JSON.readTree(argsJson))), "tool_use", new Chat.Usage(120, 15, 0));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
    }

    private static Function<Chat.Request, Chat.Reply> answer(String text) {
        return req -> new Chat.Reply(text, List.of(), "end", new Chat.Usage(300, 40, 100));
    }

    private JsonNode ask(Map<String, Object> body) throws Exception {
        return body(mvc.perform(jsonBody(auth(post("/api/lectures/ask"), user), body)).andExpect(status().isOk()));
    }

    /** The tool results the model was sent in its last request. */
    private static List<Chat.ToolResult> lastResults() {
        List<Chat.Message> m = MODEL.requests.get(MODEL.requests.size() - 1).messages();
        return ((Chat.ToolResults) m.get(m.size() - 1)).results();
    }

    @Test
    void modelUseIsChargedToTheAskerAndASpentBudgetFallsBackToPassagesWithAnInboxNotice() throws Exception {
        String learner = newUser("budget");
        long id = jdbc.queryForObject("SELECT id FROM app_user WHERE username = ?", Long.class, usernameOf(learner));
        mvc.perform(jsonBody(auth(put("/api/admin/users/" + id + "/llm-budget"), admin),
            Map.of("dailyTokens", 400))).andExpect(status().isOk());

        MODEL.replies.add(call("search_lectures", "{\"query\":\"binary search halving\"}"));
        MODEL.replies.add(answer("It halves the range each step [S1]."));
        JsonNode first = body(mvc.perform(jsonBody(auth(post("/api/lectures/ask"), learner),
            Map.of("question", "Why does binary search halve? (budget test)"))).andExpect(status().isOk()));
        assertThat(first.get("mode").asString()).isEqualTo("agent");

        // Two calls: (120 + 15) + (300 + 40) = 475 tokens, over the 400 budget.
        JsonNode usage = body(mvc.perform(auth(get("/api/me/llm-usage"), learner)));
        assertThat(usage.get("dailyTokens").asLong()).isEqualTo(400);
        assertThat(usage.get("usedToday").asLong()).isEqualTo(475);
        assertThat(usage.get("remainingToday").asLong()).isZero();
        assertThat(usage.get("days").get(0).get("calls").asInt()).isEqualTo(2);
        assertThat(usage.get("days").get(0).get("purpose").asString()).isEqualTo("agent");

        // Spent: no model call (nothing is scripted, so one would fail), the passages answer instead.
        JsonNode second = body(mvc.perform(jsonBody(auth(post("/api/lectures/ask"), learner),
            Map.of("question", "What does binary search need? (budget test 2)"))).andExpect(status().isOk()));
        assertThat(second.get("mode").asString()).isEqualTo("extractive");
        assertThat(second.get("fallback").asString()).isEqualTo("daily_ai_budget_reached");
        assertThat(MODEL.requests).hasSize(2);
        body(mvc.perform(jsonBody(auth(post("/api/lectures/ask"), learner),
            Map.of("question", "What does binary search need? (budget test 3)"))).andExpect(status().isOk()));

        // One in-app notice per day, however many questions follow.
        assertThat(body(mvc.perform(auth(get("/api/me/inbox/unread-count"), learner))).get("unread").asInt())
            .isEqualTo(1);
        JsonNode inbox = body(mvc.perform(auth(get("/api/me/inbox"), learner)));
        assertThat(inbox).hasSize(1);
        assertThat(inbox.get(0).get("type").asString()).isEqualTo("AI_BUDGET_REACHED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification n JOIN app_user u ON u.id = n.user_id "
            + "WHERE u.username = ? AND n.channel = 'EMAIL'", Integer.class, usernameOf(learner))).isZero();

        // The admin view lists the learner, and the change was audited.
        JsonNode all = body(mvc.perform(auth(get("/api/admin/llm-usage"), admin)));
        assertThat(all.findValuesAsString("username")).contains(usernameOf(learner));
        mvc.perform(auth(get("/api/admin/llm-usage"), learner)).andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM security_event WHERE type = 'LLM_BUDGET_CHANGED' "
            + "AND details->>'user' = ?", Integer.class, String.valueOf(id))).isEqualTo(1);
    }

    @Test
    void theModelSearchesTheLecturesAndCitesWhatItFound() throws Exception {
        MODEL.replies.add(call("search_lectures", "{\"query\":\"binary search logarithmic time halving\"}"));
        MODEL.replies.add(answer("Each step halves the range, so it takes log n steps [S1]."));

        JsonNode a = ask(Map.of("question", "Why is binary search logarithmic? (agent test 1)"));

        assertThat(a.get("mode").asString()).isEqualTo("agent");
        assertThat(a.get("answer").asString()).contains("[S1]");
        assertThat(a.get("cached").asBoolean()).isFalse();
        assertThat(a.get("toolCalls")).hasSize(1);
        assertThat(a.get("toolCalls").get(0).get("tool").asString()).isEqualTo("search_lectures");
        assertThat(a.get("toolCalls").get(0).get("outcome").asString()).isEqualTo("ok");
        assertThat(a.get("sources").get(0).get("n").asInt()).isEqualTo(1);
        // Other test classes share the database, so any binary search lecture may rank first.
        assertThat(a.get("sources").get(0).get("title").asString()).containsIgnoringCase("binary search");

        // The first request offered every tool; the second carried the passages back as a tool result.
        assertThat(MODEL.requests.get(0).tools()).extracting(Chat.Tool::name)
            .containsExactlyInAnyOrder("search_lectures", "list_lectures", "find_problems", "get_my_progress",
                "get_my_reviews");
        assertThat(MODEL.requests.get(0).forceAnswer()).isFalse();
        Chat.ToolResult result = lastResults().get(0);
        assertThat(result.error()).isFalse();
        assertThat(result.content()).contains("\"source\":\"S1\"").containsIgnoringCase("binary search");
    }

    @Test
    void everyAnswerCarriesItsConfidenceCitationAndGroundednessChecks() throws Exception {
        MODEL.replies.add(call("search_lectures", "{\"query\":\"binary search halving logarithmic time\"}"));
        String invented = "John Mauchly first described binary search at the Moore School in 1946.";
        MODEL.replies.add(answer("That halving is why binary search runs in logarithmic time [S1]. " + invented
            + " [S9]"));

        JsonNode a = ask(Map.of("question", "Why is binary search logarithmic? (agent checks test)"));

        // Hashing embedder, no reranker in tests: confidence is the best similarity, reported without a level.
        assertThat(a.get("confidence").get("basis").asString()).isEqualTo("similarity");
        assertThat(a.get("confidence").get("score").asDouble()).isPositive();
        // [S9] was never given to the model.
        assertThat(a.get("citations").get("outcome").asString()).isEqualTo("unknown_source");
        assertThat(a.get("citations").get("unknown")).extracting(JsonNode::asInt).containsExactly(9);
        assertThat(a.get("citations").get("cited")).extracting(JsonNode::asInt).containsExactly(1);
        // The invented sentence is the unsupported half.
        assertThat(a.get("groundedness").get("score").asDouble()).isEqualTo(0.5);
        assertThat(a.get("groundedness").get("unsupported")).extracting(JsonNode::asText)
            .containsExactly(invented);
    }

    @Test
    void anAnswerBuiltOnlyFromLecturesIsCachedUntilTheIndexChanges() throws Exception {
        Map<String, Object> q = Map.of("question", "How does binary search narrow the range? (agent cache test)");
        MODEL.replies.add(call("search_lectures", "{\"query\":\"binary search narrow range\"}"));
        MODEL.replies.add(answer("It compares with the middle element [S1]."));
        assertThat(ask(q).get("cached").asBoolean()).isFalse();

        JsonNode again = ask(q); // nothing scripted: a model call would fail the test
        assertThat(again.get("cached").asBoolean()).isTrue();
        assertThat(again.get("answer").asString()).isEqualTo("It compares with the middle element [S1].");
        assertThat(MODEL.requests).hasSize(2);

        // Re-indexing a lecture invalidates every cached answer.
        lectureService.process(graphsId);
        MODEL.replies.add(answer("Fresh answer."));
        assertThat(ask(q).get("cached").asBoolean()).isFalse();
    }

    @Test
    void answersThatUsedTheAskersOwnDataAreNeverCached() throws Exception {
        Map<String, Object> q = Map.of("question", "What should I practise next? (agent personal test)");
        MODEL.replies.add(call("get_my_progress", "{}"));
        MODEL.replies.add(call("find_problems", "{\"topic\":\"binary-search\",\"unsolved_only\":true,\"limit\":3}"));
        MODEL.replies.add(answer("Try the binary search problems you have not solved."));
        JsonNode first = ask(q);
        assertThat(first.get("toolCalls")).extracting(t -> t.get("tool").asString())
            .containsExactly("get_my_progress", "find_problems");
        assertThat(lastResults().get(0).content()).contains("\"problems\"").contains("\"solved\":false");

        MODEL.replies.add(answer("Second, uncached answer."));
        JsonNode second = ask(q);
        assertThat(second.get("cached").asBoolean()).isFalse();
        assertThat(second.get("answer").asString()).isEqualTo("Second, uncached answer.");
    }

    @Test
    void badToolCallsGoBackToTheModelAsErrorsItCanCorrect() throws Exception {
        MODEL.replies.add(call("search_lectures", "{\"query\":\"x\",\"top_k\":99}"));
        MODEL.replies.add(call("delete_everything", "{}"));
        MODEL.replies.add(call("search_lectures", "{\"query\":\"graphs\",\"lecture_id\":" + binarySearchId + "}"));
        MODEL.replies.add(answer("Done."));

        JsonNode a = ask(Map.of("question", "Tell me about graphs (agent errors test)", "lectureId", graphsId));

        assertThat(a.get("toolCalls")).extracting(t -> t.get("outcome").asString())
            .containsExactly("invalid", "unknown", "invalid");
        List<Chat.Message> history = MODEL.requests.get(3).messages();
        assertThat(((Chat.ToolResults) history.get(2)).results().get(0).content())
            .contains("top_k must be between 1 and 8");
        assertThat(((Chat.ToolResults) history.get(4)).results().get(0).content()).contains("no tool named");
        assertThat(((Chat.ToolResults) history.get(6)).results().get(0).content())
            .contains("limited to lecture " + graphsId);
        assertThat(((Chat.ToolResults) history.get(6)).results().get(0).error()).isTrue();
    }

    @Test
    void theLastAllowedTurnForcesAnAnswer() throws Exception {
        for (int i = 0; i < 4; i++) {
            MODEL.replies.add(call("list_lectures", "{}"));
        }
        MODEL.replies.add(req -> new Chat.Reply("Answer from what I found.", List.of(), "end", Chat.Usage.NONE));

        JsonNode a = ask(Map.of("question", "Which lectures exist? (agent step limit test)"));

        assertThat(MODEL.requests).hasSize(5); // max-steps
        assertThat(MODEL.requests.subList(0, 4)).allMatch(r -> !r.forceAnswer());
        assertThat(MODEL.requests.get(4).forceAnswer()).isTrue();
        assertThat(a.get("answer").asString()).isEqualTo("Answer from what I found.");
        assertThat(a.get("toolCalls")).hasSize(4);
    }

    @Test
    void whenTheModelFailsTheQuestionIsAnsweredFromThePassagesAnyway() throws Exception {
        MODEL.replies.add(call("search_lectures", "{\"query\":\"breadth first search queue\"}"));
        MODEL.replies.add(req -> {
            throw new IllegalStateException("provider timeout");
        });

        JsonNode a = ask(Map.of("question", "How does breadth-first search use a queue? (agent fallback test)"));

        assertThat(a.get("mode").asString()).isEqualTo("extractive");
        assertThat(a.get("fallback").asString()).isEqualTo("llm_error");
        assertThat(a.get("sources")).isNotEmpty();
        assertThat(a.get("toolCalls")).hasSize(1);
        assertThat(a.get("cached").asBoolean()).isFalse();
    }

    @Test
    void noFurtherModelCallStartsOnceTheTimeBudgetIsUsedUp() throws Exception {
        MODEL.replies.add(req -> {
            try {
                Thread.sleep(2_100); // a slow model turn that uses up the 2 s budget
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return call("search_lectures", "{\"query\":\"binary search sorted array\"}").apply(req);
        });
        MODEL.replies.add(answer("never asked for"));

        JsonNode a = ask(Map.of("question", "What does binary search need? (agent budget test)"));

        assertThat(MODEL.requests).hasSize(1);
        assertThat(a.get("fallback").asString()).isEqualTo("time_budget");
        assertThat(a.get("mode").asString()).isEqualTo("extractive");
        assertThat(a.get("toolCalls")).hasSize(1); // the tool the slow turn asked for still ran
        assertThat(a.get("sources")).isNotEmpty();
        assertThat(a.get("cached").asBoolean()).isFalse();
    }

    @Test
    void anAnswerCutOffAtTheOutputLimitIsMarkedAndNeverCached() throws Exception {
        Map<String, Object> q = Map.of("question", "Explain binary search in detail (agent truncation test)");
        MODEL.replies.add(req -> new Chat.Reply("Binary search halves the range each", List.of(), "max_tokens",
            Chat.Usage.NONE));
        JsonNode a = ask(q);
        assertThat(a.get("mode").asString()).isEqualTo("agent");
        assertThat(a.get("truncated").asBoolean()).isTrue();
        assertThat(a.get("fallback").isNull()).isTrue();

        MODEL.replies.add(answer("A complete answer."));
        JsonNode again = ask(q);
        assertThat(again.get("cached").asBoolean()).isFalse();
        assertThat(again.get("truncated").asBoolean()).isFalse();
        assertThat(MODEL.requests).hasSize(2);
    }

    @Test
    void aToolCallCutOffAtTheOutputLimitIsNotRun() throws Exception {
        MODEL.replies.add(req -> {
            try {
                return new Chat.Reply("", List.of(new Chat.ToolCall("c1", "search_lectures",
                    JSON.readTree("{\"query\":\"bin\"}"))), "max_tokens", Chat.Usage.NONE);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        JsonNode a = ask(Map.of("question", "How does binary search work? (agent cut tool call test)"));

        assertThat(a.get("toolCalls")).isEmpty();
        assertThat(a.get("fallback").asString()).isEqualTo("truncated");
        assertThat(a.get("sources")).isNotEmpty(); // quoted from a fresh search instead
        assertThat(MODEL.requests).hasSize(1);
    }

    @Test
    void theOneShotPathAlsoMarksAndSkipsCachingCutOffAnswers() {
        String q = "Why is binary search fast? (one-shot truncation test)";
        MODEL.replies.add(req -> new Chat.Reply("Because each step", List.of(), "max_tokens", Chat.Usage.NONE));
        LectureService.Answer a = lectureService.ask(q, null, null);
        assertThat(a.mode()).isEqualTo("generated");
        assertThat(a.truncated()).isTrue();
        assertThat(MODEL.requests.get(0).tools()).isEmpty();

        MODEL.replies.add(answer("Each step halves the range [S1]."));
        LectureService.Answer b = lectureService.ask(q, null, null);
        assertThat(b.cached()).isFalse();
        assertThat(b.truncated()).isFalse();
        assertThat(lectureService.ask(q, null, null).cached()).isTrue(); // the complete answer was cached
    }

    @Test
    void theIndexVersionIsRaisedInPostgresWithEveryIndexChange() throws Exception {
        long before = jdbc.queryForObject("SELECT version FROM rag_index_version", Long.class);
        long extra = add(admin, "Agent test: throwaway", "heap", "heaps.srt");
        long afterIndex = jdbc.queryForObject("SELECT version FROM rag_index_version", Long.class);
        assertThat(afterIndex).isGreaterThan(before);

        mvc.perform(auth(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
            .delete("/api/admin/lectures/" + extra), admin)).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT version FROM rag_index_version", Long.class))
            .isGreaterThan(afterIndex);
    }

    @Test
    void reindexingReusesVectorsForUnchangedText() {
        LectureService.Processed p = lectureService.process(binarySearchId);
        assertThat(p.chunks()).isPositive();
        assertThat(p.reused()).isEqualTo(p.chunks());
    }

    @Test
    void llmToolAndRankingMetricsAreExported() throws Exception {
        MODEL.replies.add(call("search_lectures", "{\"query\":\"depth first search stack\"}"));
        MODEL.replies.add(answer("It uses a stack [S1]."));
        ask(Map.of("question", "What does depth-first search use? (agent metrics test)"));

        String metrics = mvc.perform(get("/actuator/prometheus")).andReturn().getResponse().getContentAsString();
        assertThat(metrics)
            .contains("dsaledger_llm_chat_seconds_count{")
            .contains("dsaledger_llm_tokens_total{")
            .contains("type=\"cache_read\"")
            .contains("dsaledger_agent_tool_seconds_count{")
            .contains("tool=\"search_lectures\"")
            .contains("dsaledger_rag_retrievals_total{")
            .contains("dsaledger_rag_top_similarity_count")
            .contains("dsaledger_rag_cache_total{")
            .contains("dsaledger_rag_index_stage_seconds_count{")
            .contains("resilience4j_circuitbreaker_state{");
        assertThat(metrics).doesNotContain("depth-first search use");
    }
}
