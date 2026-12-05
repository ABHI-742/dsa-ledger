package com.abhi.dsaledger.jobs;

import java.time.Instant;

import com.fasterxml.jackson.databind.JsonNode;

public record Job(long id, String type, JsonNode payload, String status, int attempts, int maxAttempts,
                  Instant runAt, String lastError, JsonNode result, Long ownerId, Instant createdAt,
                  Instant finishedAt) {

    /** Thrown by a handler for failures that retrying cannot fix (bad input, missing user): goes straight to DEAD. */
    public static class PermanentFailure extends RuntimeException {
        public PermanentFailure(String message) {
            super(message);
        }

        public PermanentFailure(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
