package com.abhi.dsaledger.usage;

import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Daily model budgets and prices. {@code dailyTokens} is per role (USER, MODERATOR, ADMIN): input plus output
 * tokens a day, after which answers fall back to quoting passages; a user's own budget (set by an admin) wins.
 * {@code prices} is per model name as the provider reports it (e.g. {@code anthropic:claude-haiku-5-5}), in
 * millionths of a dollar per million tokens; a model without a price costs 0.
 */
@ConfigurationProperties("dsaledger.ai-budget")
public record AiBudgetProperties(@DefaultValue("true") boolean enabled,
                                 @DefaultValue Map<String, Long> dailyTokens,
                                 @DefaultValue Map<String, Price> prices) {

    public record Price(long inputPerMillion, long outputPerMillion, long cacheReadPerMillion) {
    }

    /** Used when a role has no entry: 200k tokens is roughly a hundred answers. */
    static final long DEFAULT_DAILY_TOKENS = 200_000;

    public long dailyTokensFor(String role) {
        Long v = dailyTokens == null ? null : dailyTokens.get(role);
        return v == null ? DEFAULT_DAILY_TOKENS : v;
    }
}
