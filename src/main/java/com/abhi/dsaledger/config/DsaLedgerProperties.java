package com.abhi.dsaledger.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("dsaledger")
public record DsaLedgerProperties(Jwt jwt, Admin admin, LeetCode leetcode, Rag rag, Embedding embedding, Llm llm,
                                  Jobs jobs, RateLimit rateLimit) {

    public record Jwt(String secret, Duration ttl, Duration refreshTtl) {
    }

    public record Admin(String username, String password) {
    }

    public record LeetCode(String baseUrl, int recentLimit, boolean syncEnabled, Duration syncInterval) {
    }

    public record Rag(int chunkTargetChars, int chunkOverlapChars, int topK, String retrieval) {
    }

    public record Embedding(String provider, int dimensions, String baseUrl, String apiKey, String model,
                            String modelDir, int maxTokens, int threads) {
    }

    /**
     * Background job queue. {@code concurrency} is per instance; {@code lease} is how long a claimed job may run
     * before another instance assumes its worker died and takes it over.
     */
    public record Jobs(boolean enabled, Duration pollInterval, int concurrency, Duration lease, int maxAttempts,
                       Duration backoffBase, Duration backoffMax) {
    }

    /** Per minute, with a burst allowance. Auth endpoints are keyed by client IP, questions by user. */
    public record RateLimit(boolean enabled, int authPerMinute, int authBurst, int askPerMinute, int askBurst) {
    }

    public record Llm(String provider, String baseUrl, String apiKey, String model, int maxTokens, Duration timeout) {
    }
}
