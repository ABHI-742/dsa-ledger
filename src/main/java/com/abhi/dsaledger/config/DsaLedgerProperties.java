package com.abhi.dsaledger.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("dsaledger")
public record DsaLedgerProperties(Jwt jwt, Admin admin, LeetCode leetcode, Rag rag, Embedding embedding, Llm llm,
                                  Jobs jobs, RateLimit rateLimit, Password password,
                                  LoginProtection loginProtection, Account account, Mail mail, Audit audit) {

    /**
     * Access tokens: signed with an asymmetric key from {@code signingKeys} (a JWK Set as JSON) or
     * {@code signingKeysFile}; {@code activeKeyId} picks the signing key (default: the first). Tokens carry and
     * must match {@code issuer} and {@code audience}. See {@link JwtKeys}.
     */
    public record Jwt(String issuer, String audience, String signingKeys, String signingKeysFile, String activeKeyId,
                      boolean allowGeneratedKey, Duration ttl, Duration refreshTtl) {
    }

    /**
     * {@code encoder} hashes new and upgraded passwords: bcrypt, argon2, pbkdf2 or scrypt. Hashes made with any
     * of them keep verifying after a switch, and are re-hashed with the new one at the user's next login.
     */
    public record Password(String encoder, int bcryptStrength, int minLength, String blocklist, String breachCheck,
                           String breachCheckUrl, Duration breachCheckTimeout) {
    }

    /**
     * Per-account backoff: {@code maxFailures} wrong passwords in a row are free, then each one locks the name for
     * {@code lockBase}, doubling up to {@code lockMax}. The count is forgotten after {@code failureWindow} of quiet.
     */
    public record LoginProtection(boolean enabled, int maxFailures, Duration failureWindow, Duration lockBase,
                                  Duration lockMax) {
    }

    /** {@code requirePasswordChange}: the bootstrap admin must set its own password before doing anything else. */
    public record Admin(String username, String password, boolean requirePasswordChange) {
    }

    /**
     * Email-based account recovery. Links in emails point at {@code appBaseUrl}. Reset requests per address are
     * limited to {@code resetRequestsPerHour}; beyond that they are silently dropped (same 202 answer).
     */
    public record Account(Duration resetTokenTtl, Duration verifyTokenTtl, int resetRequestsPerHour,
                          String appBaseUrl) {
    }

    /** {@code provider}: smtp (spring.mail.* settings) or log (writes messages to the log; development only). */
    public record Mail(String provider, String from) {
    }

    public record Audit(Duration retention) {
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

    /**
     * Per minute, with a burst allowance. Auth and refresh are keyed by client IP, questions by user. Refresh has
     * its own, larger allowance: every page load refreshes, and a 256-bit token cannot be guessed anyway.
     */
    public record RateLimit(boolean enabled, int authPerMinute, int authBurst, int askPerMinute, int askBurst,
                            @DefaultValue("60") int refreshPerMinute, @DefaultValue("20") int refreshBurst) {
    }

    public record Llm(String provider, String baseUrl, String apiKey, String model, int maxTokens, Duration timeout) {
    }
}
