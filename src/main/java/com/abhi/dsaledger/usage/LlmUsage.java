package com.abhi.dsaledger.usage;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;

import com.abhi.dsaledger.ai.LlmCallScope;
import com.abhi.dsaledger.notify.NotificationType;
import com.abhi.dsaledger.notify.Notifications;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Records model use per user and day, and decides whether a user may still use the model today. Days are UTC, so
 * every user's budget resets at the same moment.
 */
@Service
public class LlmUsage {

    private static final Logger log = LoggerFactory.getLogger(LlmUsage.class);

    public record Budget(long dailyTokens, long usedToday, boolean overridden) {
        public long remaining() {
            return Math.max(0, dailyTokens - usedToday);
        }
    }

    private final JdbcClient jdbc;
    private final AiBudgetProperties config;
    private final Notifications notifications;
    private final MeterRegistry meters;
    private final Clock clock;

    public LlmUsage(JdbcClient jdbc, AiBudgetProperties config, Notifications notifications, MeterRegistry meters,
                    Clock clock) {
        this.jdbc = jdbc;
        this.config = config;
        this.notifications = notifications;
        this.meters = meters;
        this.clock = clock;
    }

    /** Model calls on this thread until the scope closes are charged to {@code userId}. */
    public LlmCallScope scope(long userId, String purpose) {
        return LlmCallScope.open(userId, purpose, this::save);
    }

    public Budget budget(long userId) {
        Map<String, Object> u = jdbc.sql("SELECT role, llm_daily_token_budget FROM app_user WHERE id = ?").param(userId)
            .query().singleRow();
        Number own = (Number) u.get("llm_daily_token_budget");
        long daily = own != null ? own.longValue() : config.dailyTokensFor(String.valueOf(u.get("role")));
        long used = jdbc.sql("SELECT coalesce(sum(input + output), 0) FROM llm_usage WHERE user_id = ? AND day = ?")
            .param(userId).param(today()).query(Long.class).single();
        return new Budget(daily, used, own != null);
    }

    /**
     * True when the user may call the model now. When not, tells them once a day in the app, and counts it as
     * {@code dsaledger.ai.budget_reached}.
     */
    public boolean allows(long userId) {
        if (!config.enabled()) {
            return true;
        }
        if (budget(userId).remaining() > 0) {
            return true;
        }
        meters.counter("dsaledger.ai.budget_reached").increment();
        try {
            notifications.queue(userId, NotificationType.AI_BUDGET_REACHED, Map.of("day", today().toString()),
                Notifications.Key.once("ai-budget:" + userId + ":" + today()));
        } catch (RuntimeException e) {
            log.warn("Could not record the AI budget notice for user {}: {}", userId, e.toString());
        }
        return false;
    }

    private void save(LlmCallScope scope) {
        try {
            scope.byModel().forEach((model, t) -> {
                AiBudgetProperties.Price p = config.prices() == null ? null : config.prices().get(model);
                long cost = p == null ? 0 : (t.input * p.inputPerMillion() + t.output * p.outputPerMillion()
                    + t.cacheRead * p.cacheReadPerMillion()) / 1_000_000;
                jdbc.sql("""
                    INSERT INTO llm_usage AS u (user_id, day, model, purpose, calls, input, output, cache_read,
                                                cost_micros)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (user_id, day, model, purpose) DO UPDATE SET
                        calls = u.calls + EXCLUDED.calls, input = u.input + EXCLUDED.input,
                        output = u.output + EXCLUDED.output, cache_read = u.cache_read + EXCLUDED.cache_read,
                        cost_micros = u.cost_micros + EXCLUDED.cost_micros
                    """).param(scope.userId()).param(today()).param(truncate(model)).param(scope.purpose()).param(t.calls).param(t.input).param(t.output).param(t.cacheRead).param(cost).update();
                meters.counter("dsaledger.ai.cost_micros", "model", model).increment(cost);
            });
        } catch (RuntimeException e) {
            // Usage is accounting: losing one row must not fail the answer that was already produced.
            log.warn("Could not record model usage for user {}: {}", scope.userId(), e.toString());
        }
    }

    private LocalDate today() {
        return LocalDate.now(clock.withZone(ZoneOffset.UTC));
    }

    private static String truncate(String s) {
        return s.length() > 80 ? s.substring(0, 80) : s;
    }
}
