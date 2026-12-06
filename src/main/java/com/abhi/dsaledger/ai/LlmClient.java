package com.abhi.dsaledger.ai;

import java.util.List;

/**
 * A language-model backend. The default ({@link #NONE}) generates nothing: callers fall back to
 * deterministic output, so the app runs and is tested without any paid API.
 *
 * <p>{@link #chat} is the full interface (conversation history, tools, token usage); {@link #complete} is the
 * one-question shortcut on top of it.
 */
public interface LlmClient {

    boolean enabled();

    String name();

    /** True when {@link #chat} accepts tools. */
    default boolean supportsTools() {
        return false;
    }

    default Chat.Reply chat(Chat.Request request) {
        throw new UnsupportedOperationException(name() + " does not support chat");
    }

    default String complete(String system, String user) {
        return chat(new Chat.Request(system, List.of(new Chat.UserText(user)), List.of(), false)).text();
    }

    LlmClient NONE = new LlmClient() {
        @Override
        public boolean enabled() {
            return false;
        }

        @Override
        public String complete(String system, String user) {
            throw new IllegalStateException("no LLM provider configured (set LLM_PROVIDER)");
        }

        @Override
        public Chat.Reply chat(Chat.Request request) {
            throw new IllegalStateException("no LLM provider configured (set LLM_PROVIDER)");
        }

        @Override
        public String name() {
            return "none";
        }
    };
}
