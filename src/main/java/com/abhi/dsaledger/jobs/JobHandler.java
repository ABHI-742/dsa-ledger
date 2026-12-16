package com.abhi.dsaledger.jobs;

import org.jspecify.annotations.Nullable;

import tools.jackson.databind.JsonNode;

/** One kind of background work. Handlers must be idempotent: a job can run more than once (retry, lease expiry). */
public interface JobHandler {

    record Context(long jobId, int attempt, int maxAttempts) {
        public boolean lastAttempt() {
            return attempt >= maxAttempts;
        }
    }

    String type();

    /** Returns a JSON-serialisable result (or null). Throw {@link Job.PermanentFailure} to skip retries. */
    Object handle(JsonNode payload, Context ctx) throws Exception;

    /** Called once when the job is given up on (DEAD), so the handler can record the failure on its entity. */
    default void onDead(JsonNode payload, @Nullable String error) {
    }
}
