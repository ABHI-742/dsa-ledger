package com.abhi.dsaledger.sync;

import java.time.Instant;
import java.util.List;

/** Source of a user's recently accepted submissions. Behind an interface so tests and other sources can stand in. */
public interface LeetCodeClient {

    record AcceptedSubmission(String titleSlug, String title, Instant acceptedAt) {
    }

    List<AcceptedSubmission> recentAccepted(String username, int limit);

    /** The "About me" text of a public profile; empty when the user does not exist or the source has no profiles. */
    default java.util.Optional<String> aboutMe(String username) {
        return java.util.Optional.empty();
    }

    /**
     * {@code retryable} separates "try again later" (network, HTTP 5xx/429, circuit open) from answers that
     * will not change on retry (LeetCode says the user does not exist). Only retryable failures count towards
     * opening the circuit breaker, and only they are retried by the job queue.
     */
    class LeetCodeException extends RuntimeException {
        private final boolean retryable;

        public LeetCodeException(String message, boolean retryable) {
            super(message);
            this.retryable = retryable;
        }

        public LeetCodeException(String message, Throwable cause) {
            super(message, cause);
            this.retryable = true;
        }

        public boolean retryable() {
            return retryable;
        }
    }
}
