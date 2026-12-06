package com.abhi.dsaledger.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/**
 * Anthropic Messages API (POST {base}/v1/messages). The RestClient carries the x-api-key and version headers.
 *
 * <p>Tools go in {@code tools} with an {@code input_schema}; the model answers with {@code tool_use} blocks, and
 * their results go back as {@code tool_result} blocks in the next user message. With {@code promptCache} the
 * system prompt is marked {@code cache_control: ephemeral}, which caches the tools and the system prompt
 * together (the provider ignores the mark below its minimum prompt size).
 */
public class AnthropicClient implements LlmClient {

    private final RestClient http;
    private final String model;
    private final int maxTokens;
    private final boolean promptCache;

    public AnthropicClient(RestClient http, String model, int maxTokens) {
        this(http, model, maxTokens, false);
    }

    public AnthropicClient(RestClient http, String model, int maxTokens, boolean promptCache) {
        this.http = http;
        this.model = model;
        this.maxTokens = maxTokens;
        this.promptCache = promptCache;
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public boolean supportsTools() {
        return true;
    }

    @Override
    public Chat.Reply chat(Chat.Request request) {
        JsonNode body = http.post().uri("/v1/messages")
            .contentType(MediaType.APPLICATION_JSON)
            .body(requestBody(request))
            .retrieve()
            .body(JsonNode.class);
        if (body == null) {
            throw new IllegalStateException("messages response was empty");
        }
        return reply(body);
    }

    Map<String, Object> requestBody(Chat.Request request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("max_tokens", maxTokens);
        body.put("system", promptCache
            ? List.of(Map.of("type", "text", "text", request.system(), "cache_control", Map.of("type", "ephemeral")))
            : request.system());
        body.put("messages", request.messages().stream().map(AnthropicClient::message).toList());
        if (!request.tools().isEmpty()) {
            body.put("tools", request.tools().stream()
                .map(t -> Map.of("name", t.name(), "description", t.description(), "input_schema", t.inputSchema()))
                .toList());
            if (request.forceAnswer()) {
                body.put("tool_choice", Map.of("type", "none"));
            }
        }
        return body;
    }

    private static Map<String, Object> message(Chat.Message m) {
        return switch (m) {
            case Chat.UserText u -> Map.of("role", "user", "content", u.text());
            case Chat.AssistantTurn a -> {
                List<Map<String, Object>> content = new ArrayList<>();
                if (a.text() != null && !a.text().isBlank()) {
                    content.add(Map.of("type", "text", "text", a.text()));
                }
                for (Chat.ToolCall c : a.toolCalls()) {
                    content.add(Map.of("type", "tool_use", "id", c.id(), "name", c.name(), "input", c.input()));
                }
                yield Map.of("role", "assistant", "content", content);
            }
            case Chat.ToolResults r -> Map.of("role", "user", "content", r.results().stream()
                .map(x -> Map.<String, Object>of("type", "tool_result", "tool_use_id", x.callId(),
                    "content", x.content(), "is_error", x.error()))
                .toList());
        };
    }

    private static Chat.Reply reply(JsonNode body) {
        StringBuilder text = new StringBuilder();
        List<Chat.ToolCall> calls = new ArrayList<>();
        for (JsonNode block : body.path("content")) {
            switch (block.path("type").asText()) {
                case "text" -> text.append(text.isEmpty() ? "" : "\n").append(block.path("text").asText());
                case "tool_use" -> calls.add(new Chat.ToolCall(block.path("id").asText(), block.path("name").asText(),
                    block.path("input")));
                default -> {
                    // thinking and other blocks are not part of the answer
                }
            }
        }
        if (text.isEmpty() && calls.isEmpty()) {
            throw new IllegalStateException("messages response had no text block");
        }
        JsonNode usage = body.path("usage");
        String raw = body.path("stop_reason").asText("");
        String stop = switch (raw) {
            case "end_turn", "stop_sequence" -> "end";
            case "" -> "unknown";
            default -> raw; // tool_use, max_tokens, refusal, ...
        };
        return new Chat.Reply(text.toString().trim(), calls, stop, new Chat.Usage(
            usage.path("input_tokens").asInt(), usage.path("output_tokens").asInt(),
            usage.path("cache_read_input_tokens").asInt()));
    }

    @Override
    public String name() {
        return "anthropic:" + model;
    }
}
