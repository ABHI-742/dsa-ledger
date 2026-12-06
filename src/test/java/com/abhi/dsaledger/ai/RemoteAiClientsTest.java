package com.abhi.dsaledger.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

/** The remote providers are checked against canned HTTP responses only: no real API is called in tests. */
class RemoteAiClientsTest {

    @Test
    void openAiChatSendsSystemAndUserMessagesAndReadsTheReply() {
        RestClient.Builder b = RestClient.builder().baseUrl("https://llm.test/v1");
        MockRestServiceServer server = MockRestServiceServer.bindTo(b).build();
        server.expect(requestTo("https://llm.test/v1/chat/completions"))
            .andExpect(jsonPath("$.model").value("m1"))
            .andExpect(jsonPath("$.max_tokens").value(100))
            .andExpect(jsonPath("$.messages[0].role").value("system"))
            .andExpect(jsonPath("$.messages[0].content").value("sys"))
            .andExpect(jsonPath("$.messages[1].content").value("question"))
            .andRespond(withSuccess("""
                {"choices":[{"message":{"role":"assistant","content":"  the answer [S1]  "}}]}""",
                MediaType.APPLICATION_JSON));

        assertThat(new OpenAiChatClient(b.build(), "m1", 100).complete("sys", "question")).isEqualTo("the answer [S1]");
        server.verify();
    }

    @Test
    void anthropicSendsSystemSeparatelyAndReadsTheFirstTextBlock() {
        RestClient.Builder b = RestClient.builder().baseUrl("https://anthropic.test")
            .defaultHeader("anthropic-version", "2023-06-01");
        MockRestServiceServer server = MockRestServiceServer.bindTo(b).build();
        server.expect(requestTo("https://anthropic.test/v1/messages"))
            .andExpect(header("anthropic-version", "2023-06-01"))
            .andExpect(jsonPath("$.system").value("sys"))
            .andExpect(jsonPath("$.messages[0].role").value("user"))
            .andExpect(jsonPath("$.messages[0].content").value("question"))
            .andRespond(withSuccess("""
                {"content":[{"type":"thinking","thinking":"..."},{"type":"text","text":"answer"}]}""",
                MediaType.APPLICATION_JSON));

        assertThat(new AnthropicClient(b.build(), "m2", 100).complete("sys", "question")).isEqualTo("answer");
    }

    @Test
    void openAiEmbeddingsAskForTheColumnSizeAndRestoreInputOrder() {
        RestClient.Builder b = RestClient.builder().baseUrl("https://emb.test/v1");
        MockRestServiceServer server = MockRestServiceServer.bindTo(b).build();
        server.expect(requestTo("https://emb.test/v1/embeddings"))
            .andExpect(jsonPath("$.dimensions").value(3))
            .andExpect(jsonPath("$.input[1]").value("second"))
            .andRespond(withSuccess("""
                {"data":[{"index":1,"embedding":[0,3,4]},{"index":0,"embedding":[1,0,0]}]}""",
                MediaType.APPLICATION_JSON));

        List<float[]> v = new OpenAiEmbeddingClient(b.build(), "e", 3).embed(List.of("first", "second"));
        assertThat(v.get(0)).containsExactly(1f, 0f, 0f);
        assertThat(v.get(1)).containsExactly(0f, 0.6f, 0.8f); // normalised
    }

    @Test
    void embeddingsWithTheWrongSizeAreRejected() {
        RestClient.Builder b = RestClient.builder().baseUrl("https://emb.test/v1");
        MockRestServiceServer server = MockRestServiceServer.bindTo(b).build();
        server.expect(requestTo("https://emb.test/v1/embeddings"))
            .andRespond(withSuccess("{\"data\":[{\"index\":0,\"embedding\":[1,0]}]}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> new OpenAiEmbeddingClient(b.build(), "e", 3).embed(List.of("x")))
            .hasMessageContaining("expected 3 dimensions");
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private static Chat.Request toolConversation(boolean forceAnswer) throws Exception {
        Chat.Tool search = new Chat.Tool("search_lectures", "Search", Map.of("type", "object",
            "properties", Map.of("query", Map.of("type", "string"))));
        return new Chat.Request("sys", List.of(
            new Chat.UserText("why log n?"),
            new Chat.AssistantTurn("Let me look.", List.of(new Chat.ToolCall("c1", "search_lectures",
                JSON.readTree("{\"query\":\"binary search\"}")))),
            new Chat.ToolResults(List.of(new Chat.ToolResult("c1", "{\"passages\":[]}", false)))),
            List.of(search), forceAnswer);
    }

    @Test
    void anthropicSendsToolsAndToolResultsAndReadsToolUseAndUsage() throws Exception {
        RestClient.Builder b = RestClient.builder().baseUrl("https://anthropic.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(b).build();
        server.expect(requestTo("https://anthropic.test/v1/messages"))
            .andExpect(jsonPath("$.system[0].text").value("sys"))
            .andExpect(jsonPath("$.system[0].cache_control.type").value("ephemeral"))
            .andExpect(jsonPath("$.tools[0].name").value("search_lectures"))
            .andExpect(jsonPath("$.tools[0].input_schema.type").value("object"))
            .andExpect(jsonPath("$.tool_choice.type").value("none"))
            .andExpect(jsonPath("$.messages[1].role").value("assistant"))
            .andExpect(jsonPath("$.messages[1].content[0].text").value("Let me look."))
            .andExpect(jsonPath("$.messages[1].content[1].type").value("tool_use"))
            .andExpect(jsonPath("$.messages[1].content[1].id").value("c1"))
            .andExpect(jsonPath("$.messages[1].content[1].input.query").value("binary search"))
            .andExpect(jsonPath("$.messages[2].role").value("user"))
            .andExpect(jsonPath("$.messages[2].content[0].type").value("tool_result"))
            .andExpect(jsonPath("$.messages[2].content[0].tool_use_id").value("c1"))
            .andExpect(jsonPath("$.messages[2].content[0].is_error").value(false))
            .andRespond(withSuccess("""
                {"content":[{"type":"text","text":"Checking."},
                  {"type":"tool_use","id":"c2","name":"list_lectures","input":{}}],
                 "stop_reason":"tool_use",
                 "usage":{"input_tokens":50,"output_tokens":7,"cache_read_input_tokens":40}}""",
                MediaType.APPLICATION_JSON));

        Chat.Reply r = new AnthropicClient(b.build(), "m", 100, true).chat(toolConversation(true));
        assertThat(r.text()).isEqualTo("Checking.");
        assertThat(r.toolCalls()).extracting(Chat.ToolCall::id, Chat.ToolCall::name)
            .containsExactly(org.assertj.core.groups.Tuple.tuple("c2", "list_lectures"));
        assertThat(r.stopReason()).isEqualTo("tool_use");
        assertThat(r.usage()).isEqualTo(new Chat.Usage(50, 7, 40));
        server.verify();
    }

    @Test
    void openAiSendsFunctionsAndToolMessagesAndParsesArguments() throws Exception {
        RestClient.Builder b = RestClient.builder().baseUrl("https://llm.test/v1");
        MockRestServiceServer server = MockRestServiceServer.bindTo(b).build();
        server.expect(requestTo("https://llm.test/v1/chat/completions"))
            .andExpect(jsonPath("$.tools[0].type").value("function"))
            .andExpect(jsonPath("$.tools[0].function.name").value("search_lectures"))
            .andExpect(jsonPath("$.tools[0].function.parameters.type").value("object"))
            .andExpect(jsonPath("$.tool_choice").doesNotExist())
            .andExpect(jsonPath("$.messages[0].role").value("system"))
            .andExpect(jsonPath("$.messages[2].role").value("assistant"))
            .andExpect(jsonPath("$.messages[2].tool_calls[0].id").value("c1"))
            .andExpect(jsonPath("$.messages[2].tool_calls[0].function.arguments").value("{\"query\":\"binary search\"}"))
            .andExpect(jsonPath("$.messages[3].role").value("tool"))
            .andExpect(jsonPath("$.messages[3].tool_call_id").value("c1"))
            .andRespond(withSuccess("""
                {"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,
                  "tool_calls":[{"id":"c2","type":"function",
                    "function":{"name":"search_lectures","arguments":"{\\"query\\":\\"heaps\\"}"}}]}}],
                 "usage":{"prompt_tokens":80,"completion_tokens":9,"prompt_tokens_details":{"cached_tokens":64}}}""",
                MediaType.APPLICATION_JSON));

        Chat.Reply r = new OpenAiChatClient(b.build(), "m", 100).chat(toolConversation(false));
        assertThat(r.text()).isEmpty();
        assertThat(r.toolCalls().get(0).input().get("query").asText()).isEqualTo("heaps");
        assertThat(r.stopReason()).isEqualTo("tool_use");
        assertThat(r.usage()).isEqualTo(new Chat.Usage(80, 9, 64));
        server.verify();
    }

    @Test
    void observedClientCountsTokensTimesCallsAndOpensItsCircuit() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        ObservationRegistry observations = ObservationRegistry.create();
        observations.observationConfig().observationHandler(new DefaultMeterObservationHandler(meters));
        java.util.concurrent.atomic.AtomicBoolean fail = new java.util.concurrent.atomic.AtomicBoolean();
        LlmClient fake = new LlmClient() {
            public boolean enabled() { return true; }
            public String name() { return "fake"; }
            public Chat.Reply chat(Chat.Request r) {
                if (fail.get()) {
                    throw new IllegalStateException("down");
                }
                return new Chat.Reply("ok", List.of(), "end", new Chat.Usage(10, 3, 0));
            }
        };
        ObservedLlmClient client = new ObservedLlmClient(fake, observations, meters,
            io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.custom().slidingWindowSize(2)
                .minimumNumberOfCalls(2).failureRateThreshold(50).build());

        assertThat(client.complete("s", "u")).isEqualTo("ok");
        assertThat(meters.counter("dsaledger.llm.tokens", "provider", "fake", "type", "input").count()).isEqualTo(10);
        assertThat(meters.counter("dsaledger.llm.tokens", "provider", "fake", "type", "output").count()).isEqualTo(3);
        assertThat(meters.find("dsaledger.llm.chat").tag("stop_reason", "end").timer().count()).isEqualTo(1);

        fail.set(true);
        assertThatThrownBy(() -> client.complete("s", "u")).hasMessage("down");
        assertThat(client.breaker().getState())
            .isEqualTo(io.github.resilience4j.circuitbreaker.CircuitBreaker.State.OPEN);
        assertThatThrownBy(() -> client.complete("s", "u"))
            .isInstanceOf(io.github.resilience4j.circuitbreaker.CallNotPermittedException.class);
    }

    @Test
    void noneProviderIsDisabled() {
        assertThat(LlmClient.NONE.enabled()).isFalse();
        assertThatThrownBy(() -> LlmClient.NONE.complete("a", "b")).isInstanceOf(IllegalStateException.class);
    }
}
