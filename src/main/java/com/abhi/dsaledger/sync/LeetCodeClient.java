package com.abhi.dsaledger.sync;

import java.time.Instant;
import java.util.List;

/** Source of a user's recently accepted submissions. Behind an interface so tests and other sources can stand in. */
public interface LeetCodeClient {

    record AcceptedSubmission(String titleSlug, String title, Instant acceptedAt) {
    }

    List<AcceptedSubmission> recentAccepted(String username, int limit);

    class LeetCodeException extends RuntimeException {
        public LeetCodeException(String message) {
            super(message);
        }

        public LeetCodeException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
