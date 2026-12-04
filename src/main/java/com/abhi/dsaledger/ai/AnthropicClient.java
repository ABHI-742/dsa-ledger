package com.abhi.dsaledger.ai;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/** Anthropic Messages API (POST {base}/v1/messages). The RestClient carries the x-api-key and version headers. */
public class AnthropicClient implements LlmClient {

    private final RestClient http;
    private final String model;
    private final int maxTokens;

    public AnthropicClient(RestClient http, String model, int maxTokens) {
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
        JsonNode body = http.post().uri("/v1/messages")
            .contentType(MediaType.APPLICATION_JSON)
            .body(Map.of(
                "model", model,
                "max_tokens", maxTokens,
                "system", system,
                "messages", List.of(Map.of("role", "user", "content", user))))
            .retrieve()
            .body(JsonNode.class);
        if (body != null) {
            for (JsonNode block : body.path("content")) {
                if ("text".equals(block.path("type").asText())) {
                    return block.path("text").asText().trim();
                }
            }
        }
        throw new IllegalStateException("messages response had no text block");
    }

    @Override
    public String name() {
        return "anthropic:" + model;
    }
}
