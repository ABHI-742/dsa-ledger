package com.abhi.dsaledger.ai;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/** Any OpenAI-compatible POST {base}/chat/completions endpoint (OpenAI, Ollama, vLLM, LM Studio, ...). */
public class OpenAiChatClient implements LlmClient {

    private final RestClient http;
    private final String model;
    private final int maxTokens;

    public OpenAiChatClient(RestClient http, String model, int maxTokens) {
        this.http = http;
        this.model = model;
        this.maxTokens = maxTokens;
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public String complete(String system, String user) {
        JsonNode body = http.post().uri("/chat/completions")
            .contentType(MediaType.APPLICATION_JSON)
            .body(Map.of(
                "model", model,
                "max_tokens", maxTokens,
                "messages", List.of(
                    Map.of("role", "system", "content", system),
                    Map.of("role", "user", "content", user))))
            .retrieve()
            .body(JsonNode.class);
        JsonNode content = body == null ? null : body.path("choices").path(0).path("message").path("content");
        if (content == null || !content.isTextual()) {
            throw new IllegalStateException("chat completion response had no message content");
        }
        return content.asText().trim();
    }

    @Override
    public String name() {
        return "openai:" + model;
    }
}
