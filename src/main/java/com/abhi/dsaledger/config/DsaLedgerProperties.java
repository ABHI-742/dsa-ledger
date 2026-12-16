package com.abhi.dsaledger.config;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("dsaledger")
public record DsaLedgerProperties(Jwt jwt, Admin admin, LeetCode leetcode, Rag rag, Embedding embedding, Llm llm,
                                  Jobs jobs, RateLimit rateLimit, Password password,
                                  LoginProtection loginProtection, Account account, Mail mail, Audit audit,
                                  @DefaultValue Agent agent, @DefaultValue RagCache ragCache,
                                  @DefaultValue Notifications notifications) {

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

    /**
     * Notifications. {@code schedulesEnabled}: run the hourly streak-reminder and digest checks (one instance at a
     * time). Reminders go out at {@code reminderHour} and digests on {@code digestDay} at {@code digestHour}, both in
     * the learner's time zone. Delivery records are deleted after {@code retention}.
     */
    public record Notifications(@DefaultValue("true") boolean schedulesEnabled, @DefaultValue("20") int reminderHour,
                                @DefaultValue("MONDAY") java.time.DayOfWeek digestDay,
                                @DefaultValue("8") int digestHour, @DefaultValue("P90D") Duration retention) {
    }

    public record Audit(Duration retention) {
    }

    /** {@code requireOwnership}: sync a linked account only after its owner has proved it is theirs. */
    public record LeetCode(String baseUrl, int recentLimit, boolean syncEnabled, Duration syncInterval,
                           @DefaultValue("true") boolean requireOwnership) {
    }

    /**
     * Retrieval and answering. {@code reranker} is onnx (a local cross-encoder in {@code rerankerModelDir}) or
     * none; it reorders the best {@code rerankCandidates} passages. Below {@code minConfidence} (the reranker's
     * relevance probability for the best passage; 0 turns this off) the question is answered as not covered
     * without calling the LLM. {@code groundedness} scores how much of each generated answer the passages support.
     */
    public record Rag(int chunkTargetChars, int chunkOverlapChars, int topK, String retrieval,
                      @DefaultValue("none") String reranker, String rerankerModelDir,
                      @DefaultValue("20") int rerankCandidates, @DefaultValue("512") int rerankerMaxTokens,
                      @DefaultValue("0") double minConfidence, @DefaultValue("true") boolean groundedness) {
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
     * Per minute, with a burst allowance. Auth and refresh are keyed by client IP, questions and other writes by
     * user. Refresh has its own, larger allowance: every page load refreshes, and a 256-bit token cannot be
     * guessed anyway. {@code routes} set limits for particular endpoints and are checked first (unless
     * {@code routesEnabled} is false). See
     * {@code RateLimitFilter} for the order.
     */
    public record RateLimit(boolean enabled, int authPerMinute, int authBurst, int askPerMinute, int askBurst,
                            @DefaultValue("60") int refreshPerMinute, @DefaultValue("20") int refreshBurst,
                            @DefaultValue("120") int writePerMinute, @DefaultValue("60") int writeBurst,
                            List<Route> routes, @DefaultValue("true") boolean routesEnabled,
                            @DefaultValue("30") int badTokenPerMinute, @DefaultValue("20") int badTokenBurst) {

        /**
         * One endpoint's limit. {@code method}: an HTTP method or {@code *} (default). {@code path}: a Spring path
         * pattern such as {@code /api/admin/problems/import} or {@code /api/cohorts/*}. {@code key}: {@code user}
         * (default; the IP when signed out) or {@code ip}. {@code burst} defaults to {@code perMinute}.
         */
        public record Route(String name, String method, String path, String key, int perMinute, int burst) {
        }
    }

    /**
     * {@code tools}: send tools to this provider (some OpenAI-compatible servers do not implement them).
     * {@code promptCache}: mark the system prompt cacheable (Anthropic only).
     */
    public record Llm(String provider, String baseUrl, String apiKey, String model, int maxTokens, Duration timeout,
                      @DefaultValue("true") boolean tools, @DefaultValue("true") boolean promptCache) {
    }

    /**
     * The lecture assistant's tool-calling loop. It runs only when the LLM supports tools and {@code enabled} is
     * true. {@code maxSteps} bounds model turns per question, {@code maxToolCalls} the tools run in total;
     * {@code maxResultChars} caps what one tool result sends back to the model. {@code timeBudget} bounds a whole
     * question: no further model call starts after it (so the worst case is the budget plus one LLM timeout).
     */
    public record Agent(@DefaultValue("true") boolean enabled, @DefaultValue("5") int maxSteps,
                        @DefaultValue("8") int maxToolCalls, @DefaultValue("6000") int maxResultChars,
                        @DefaultValue("PT30S") Duration timeBudget) {
    }

    /**
     * Redis caches for questions. {@code queryEmbeddingTtl}: a question's embedding, per model.
     * {@code answerTtl}: a whole answer, keyed by the index version so any lecture change invalidates it. Zero
     * turns a cache off. Answers that used the asker's own data are never cached.
     */
    public record RagCache(@DefaultValue("true") boolean enabled, @DefaultValue("P1D") Duration queryEmbeddingTtl,
                           @DefaultValue("PT1H") Duration answerTtl) {
    }
}
