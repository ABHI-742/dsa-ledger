package com.abhi.dsaledger.notify;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.auth.CurrentUser;
import com.abhi.dsaledger.web.ApiException;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The in-app inbox: the IN_APP copies of the caller's notifications, newest first. */
@RestController
@Validated
public class InboxController {

    public record Item(long id, String type, String title, String body, Instant createdAt, Instant readAt) {
    }

    private final JdbcTemplate jdbc;

    public InboxController(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Pages backwards with {@code before} (the id of the last item seen); {@code unread=true} for unread only. */
    @GetMapping("/api/me/inbox")
    public List<Item> inbox(@AuthenticationPrincipal Jwt jwt,
                            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit,
                            @RequestParam(required = false) @Min(1) Long before,
                            @RequestParam(defaultValue = "false") boolean unread) {
        return jdbc.query("""
            SELECT id, type, subject, body, created_at, read_at FROM notification
            WHERE user_id = ? AND channel = 'IN_APP' AND (?::bigint IS NULL OR id < ?)
              AND (NOT ? OR read_at IS NULL)
            ORDER BY id DESC LIMIT ?
            """, (rs, i) -> new Item(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4),
                rs.getTimestamp(5).toInstant(), instant(rs.getTimestamp(6))),
            CurrentUser.id(jwt), before, before, unread, limit);
    }

    @GetMapping("/api/me/inbox/unread-count")
    public Map<String, Long> unreadCount(@AuthenticationPrincipal Jwt jwt) {
        Long n = jdbc.queryForObject("""
            SELECT count(*) FROM notification WHERE user_id = ? AND channel = 'IN_APP' AND read_at IS NULL
            """, Long.class, CurrentUser.id(jwt));
        return Map.of("unread", n == null ? 0 : n);
    }

    /** 404 for an id that is not one of the caller's inbox items, so ids cannot be probed. */
    @PostMapping("/api/me/inbox/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void markRead(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        int n = jdbc.update("""
            UPDATE notification SET read_at = coalesce(read_at, now())
            WHERE id = ? AND user_id = ? AND channel = 'IN_APP'
            """, id, CurrentUser.id(jwt));
        if (n == 0) {
            throw ApiException.notFound("inbox item");
        }
    }

    @PostMapping("/api/me/inbox/read-all")
    public Map<String, Integer> markAllRead(@AuthenticationPrincipal Jwt jwt) {
        int n = jdbc.update("""
            UPDATE notification SET read_at = now()
            WHERE user_id = ? AND channel = 'IN_APP' AND read_at IS NULL
            """, CurrentUser.id(jwt));
        return Map.of("marked", n);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
