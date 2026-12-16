package com.abhi.dsaledger.usage;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.audit.SecurityEventType;
import com.abhi.dsaledger.auth.CurrentUser;
import com.abhi.dsaledger.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Model use and budgets: each user's own, and across accounts for admins. */
@RestController
@Validated
public class LlmUsageController {

    public record Day(LocalDate day, String model, String purpose, int calls, long input, long output,
                      long cacheRead, long costMicros) {
    }

    public record Mine(long dailyTokens, long usedToday, long remainingToday, List<Day> days) {
    }

    public record UserTotal(long userId, String username, int calls, long input, long output, long costMicros) {
    }

    /** {@code dailyTokens} null returns the user to their role's default. */
    public record BudgetChange(@Min(0) @Max(100_000_000) Integer dailyTokens) {
    }

    private final JdbcClient jdbc;
    private final LlmUsage usage;
    private final SecurityAudit audit;

    public LlmUsageController(JdbcClient jdbc, LlmUsage usage, SecurityAudit audit) {
        this.jdbc = jdbc;
        this.usage = usage;
        this.audit = audit;
    }

    @GetMapping("/api/me/llm-usage")
    public Mine mine(@AuthenticationPrincipal Jwt jwt,
                     @RequestParam(defaultValue = "30") @Min(1) @Max(90) int days) {
        long me = CurrentUser.id(jwt);
        LlmUsage.Budget b = usage.budget(me);
        return new Mine(b.dailyTokens(), b.usedToday(), b.remaining(), days(me, days));
    }

    /** Totals per user over the last {@code days} days, the most expensive first. */
    @GetMapping("/api/admin/llm-usage")
    @PreAuthorize("hasAuthority('usage:read')")
    public List<UserTotal> all(@RequestParam(defaultValue = "30") @Min(1) @Max(365) int days,
                               @RequestParam(defaultValue = "50") @Min(1) @Max(500) int limit) {
        return jdbc.sql("""
            SELECT u.user_id, a.username, sum(u.calls), sum(u.input), sum(u.output), sum(u.cost_micros)
            FROM llm_usage u JOIN app_user a ON a.id = u.user_id
            WHERE u.day > ?
            GROUP BY u.user_id, a.username
            ORDER BY sum(u.cost_micros) DESC, sum(u.input + u.output) DESC LIMIT ?
            """).param(LocalDate.now(ZoneOffset.UTC).minusDays(days)).param(limit).query((rs, i) -> new UserTotal(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getLong(4), rs.getLong(5),
                rs.getLong(6))).list();
    }

    @PutMapping("/api/admin/users/{id}/llm-budget")
    @PreAuthorize("hasAuthority('users:manage')")
    public Map<String, Object> setBudget(@AuthenticationPrincipal Jwt jwt, @PathVariable long id,
                                         @Valid @RequestBody BudgetChange req) {
        int n = jdbc.sql("UPDATE app_user SET llm_daily_token_budget = ? WHERE id = ?").param(req.dailyTokens())
            .param(id).update();
        if (n == 0) {
            throw ApiException.notFound("user");
        }
        audit.recordStaffAction(SecurityEventType.LLM_BUDGET_CHANGED, jwt,
            Map.of("user", id, "dailyTokens", req.dailyTokens() == null ? "role default" : req.dailyTokens()));
        LlmUsage.Budget b = usage.budget(id);
        return Map.of("id", id, "dailyTokens", b.dailyTokens(), "overridden", b.overridden());
    }

    private List<Day> days(long userId, int days) {
        return jdbc.sql("""
            SELECT day, model, purpose, calls, input, output, cache_read, cost_micros FROM llm_usage
            WHERE user_id = ? AND day > ? ORDER BY day DESC, model, purpose
            """).param(userId).param(LocalDate.now(ZoneOffset.UTC).minusDays(days)).query((rs, i) -> new Day(rs.getDate(1).toLocalDate(), rs.getString(2), rs.getString(3), rs.getInt(4),
                rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8))).list();
    }
}
