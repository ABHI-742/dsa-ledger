package com.abhi.dsaledger.jobs;

import org.jspecify.annotations.Nullable;

import java.time.Instant;

import tools.jackson.databind.JsonNode;

public record Job(long id, String type, JsonNode payload, String status, int attempts, int maxAttempts,
                  Instant runAt, @Nullable String lastError, @Nullable JsonNode result, @Nullable Long ownerId,
                  Instant createdAt, @Nullable Instant finishedAt) {

    /** Thrown by a handler for failures that retrying cannot fix (bad input, missing user): goes straight to DEAD. */
    public static class PermanentFailure extends RuntimeException {
        public PermanentFailure(String message) {
            super(message);
        }

        public PermanentFailure(@Nullable String message, Throwable cause) {
            super(message, cause);
        }
    }
}
