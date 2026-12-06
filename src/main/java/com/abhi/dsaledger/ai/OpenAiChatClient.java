package com.abhi.dsaledger.ai;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;

/**
 * Any OpenAI-compatible POST {base}/chat/completions endpoint (OpenAI, Ollama, vLLM, LM Studio, ...).
 *
 * <p>Tools go in {@code tools} as {@code function}s; the model answers with {@code tool_calls} whose arguments
 * are a JSON string, and each result goes back as its own {@code role: tool} message. Not every compatible
 * server implements tools; {@code supportsTools} says whether this deployment should be sent them.
 */
public class OpenAiChatClient implements LlmClient {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final RestClient http;
    private final String model;
    private final int maxTokens;
    private final boolean tools;

    public OpenAiChatClient(RestClient http, String model, int maxTokens) {
        this(http, model, maxTokens, true);
    }

    public OpenAiChatClient(RestClient http, String model, int maxTokens, boolean tools) {
        this.http = http;
        this.model = model;
        this.maxTokens = maxTokens;
        this.tools = tools;
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public boolean supportsTools() {
        return tools;
    }

    @Override
    public Chat.Reply chat(Chat.Request request) {
        JsonNode body = http.post().uri("/chat/completions")
            .contentType(MediaType.APPLICATION_JSON)
            .body(requestBody(request))
            .retrieve()
            .body(JsonNode.class);
        if (body == null) {
            throw new IllegalStateException("chat completion response was empty");
        }
        return reply(body);
    }

    Map<String, Object> requestBody(Chat.Request request) {
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", request.system()));
        for (Chat.Message m : request.messages()) {
            switch (m) {
                case Chat.UserText u -> messages.add(Map.of("role", "user", "content", u.text()));
                case Chat.AssistantTurn a -> {
                    Map<String, Object> msg = new HashMap<>();
                    msg.put("role", "assistant");
                    msg.put("content", a.text() == null || a.text().isBlank() ? null : a.text());
                    if (!a.toolCalls().isEmpty()) {
                        msg.put("tool_calls", a.toolCalls().stream().map(c -> Map.of("id", c.id(), "type", "function",
                            "function", Map.of("name", c.name(), "arguments", write(c.input())))).toList());
                    }
                    messages.add(msg);
                }
                case Chat.ToolResults r -> r.results().forEach(x -> messages.add(Map.of("role", "tool",
                    "tool_call_id", x.callId(), "content", x.error() ? "ERROR: " + x.content() : x.content())));
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("max_tokens", maxTokens);
        body.put("messages", messages);
        if (!request.tools().isEmpty()) {
            body.put("tools", request.tools().stream().map(t -> Map.of("type", "function", "function",
                Map.of("name", t.name(), "description", t.description(), "parameters", t.inputSchema()))).toList());
            if (request.forceAnswer()) {
                body.put("tool_choice", "none");
            }
        }
        return body;
    }

    private static Chat.Reply reply(JsonNode body) {
        JsonNode choice = body.path("choices").path(0);
        JsonNode message = choice.path("message");
        String text = message.path("content").isTextual() ? message.path("content").asText().trim() : "";
        List<Chat.ToolCall> calls = new ArrayList<>();
        for (JsonNode c : message.path("tool_calls")) {
            calls.add(new Chat.ToolCall(c.path("id").asText(), c.path("function").path("name").asText(),
                parse(c.path("function").path("arguments").asText("{}"))));
        }
        if (text.isEmpty() && calls.isEmpty()) {
            throw new IllegalStateException("chat completion response had no message content");
        }
        String raw = choice.path("finish_reason").asText("");
        String stop = switch (raw) {
            case "stop" -> "end";
            case "tool_calls", "function_call" -> "tool_use";
            case "length" -> "max_tokens";
            case "" -> "unknown";
            default -> raw;
        };
        JsonNode usage = body.path("usage");
        return new Chat.Reply(text, calls, stop, new Chat.Usage(usage.path("prompt_tokens").asInt(),
            usage.path("completion_tokens").asInt(),
            usage.path("prompt_tokens_details").path("cached_tokens").asInt()));
    }

    /** Arguments the model wrote that are not valid JSON reach the tool as a string it will refuse. */
    private static JsonNode parse(String arguments) {
        try {
            return JSON.readTree(arguments.isBlank() ? "{}" : arguments);
        } catch (JsonProcessingException e) {
            return JSON.getNodeFactory().textNode(arguments);
        }
    }

    private static String write(JsonNode node) {
        try {
            return JSON.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String name() {
        return "openai:" + model;
    }
}
