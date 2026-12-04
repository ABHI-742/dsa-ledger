package com.abhi.dsaledger.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("dsaledger")
public record DsaLedgerProperties(Jwt jwt, Admin admin, LeetCode leetcode, Rag rag, Embedding embedding, Llm llm) {

    public record Jwt(String secret, Duration ttl) {
    }

    public record Admin(String username, String password) {
    }

    public record LeetCode(String baseUrl, int recentLimit, boolean syncEnabled, Duration syncInterval) {
    }

    public record Rag(int chunkTargetChars, int chunkOverlapChars, int topK) {
    }

    public record Embedding(String provider, int dimensions, String baseUrl, String apiKey, String model) {
    }

    public record Llm(String provider, String baseUrl, String apiKey, String model, int maxTokens, Duration timeout) {
    }
}
