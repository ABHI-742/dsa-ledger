package com.abhi.dsaledger.ai;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;

/**
 * Provider-neutral types for a multi-turn conversation with tool calling. {@link AnthropicClient} and
 * {@link OpenAiChatClient} translate them to and from their own wire formats.
 */
public final class Chat {

    private Chat() {
    }

    /** A tool the model may call. {@code inputSchema} is a JSON Schema object for the arguments. */
    public record Tool(String name, String description, Map<String, Object> inputSchema) {
    }

    /** One call the model asked for. {@code id} pairs it with its result. */
    public record ToolCall(String id, String name, JsonNode input) {
    }

    /** The answer to one {@link ToolCall}; {@code error} tells the model the call failed. */
    public record ToolResult(String callId, @Nullable String content, boolean error) {
    }

    public sealed interface Message permits UserText, AssistantTurn, ToolResults {
    }

    public record UserText(String text) implements Message {
    }

    /** What the model said in one turn: optional text, and the tools it wants run. */
    public record AssistantTurn(String text, List<ToolCall> toolCalls) implements Message {
    }

    /** The results of every call in the preceding {@link AssistantTurn}, sent back in one message. */
    public record ToolResults(List<ToolResult> results) implements Message {
    }

    /**
     * @param forceAnswer the model may not call tools this turn (it must answer from what it has). The tools are
     *                    still sent, because a conversation that already holds tool calls needs their definitions.
     */
    public record Request(String system, List<Message> messages, List<Tool> tools, boolean forceAnswer) {
    }

    /** Token counts as the provider reported them; {@code cacheRead} is prompt tokens served from its cache. */
    public record Usage(int input, int output, int cacheRead) {
        public static final Usage NONE = new Usage(0, 0, 0);
    }

    /**
     * @param stopReason normalised: {@code end}, {@code tool_use}, {@code max_tokens} or the provider's own value
     */
    public record Reply(String text, List<ToolCall> toolCalls, String stopReason, Usage usage) {
        public boolean wantsTools() {
            return !toolCalls.isEmpty();
        }
    }
}
