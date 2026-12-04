package com.abhi.dsaledger.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.List;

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

    @Test
    void noneProviderIsDisabled() {
        assertThat(LlmClient.NONE.enabled()).isFalse();
        assertThatThrownBy(() -> LlmClient.NONE.complete("a", "b")).isInstanceOf(IllegalStateException.class);
    }
}
