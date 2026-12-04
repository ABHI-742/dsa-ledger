package com.abhi.dsaledger.ai;

/**
 * A text-completion backend. The default ({@link #NONE}) generates nothing: callers fall back to
 * deterministic output, so the app runs and is tested without any paid API.
 */
public interface LlmClient {

    boolean enabled();

    String complete(String system, String user);

    String name();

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
        public String name() {
            return "none";
        }
    };
}
