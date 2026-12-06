package com.abhi.dsaledger.agent;

import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * A read-only tool the lecture assistant's model may call. Every tool runs with the asking user's identity and
 * can see only what that user could see through the REST API; none changes anything.
 *
 * <p>Arguments come from the model, so they are untrusted input: a tool checks them with {@link ToolArgs} and
 * throws {@link ToolArgs.Invalid} for bad ones, which goes back to the model as an error it can correct.
 */
public interface AgentTool {

    String name();

    /** What the model reads to decide when to call the tool. */
    String description();

    /** JSON Schema of the arguments. */
    Map<String, Object> inputSchema();

    /** True when the result depends on who asks. An answer that used such a tool is never cached. */
    boolean personal();

    /** Returns a JSON-serialisable result. */
    Object run(JsonNode input, ToolContext context);
}
