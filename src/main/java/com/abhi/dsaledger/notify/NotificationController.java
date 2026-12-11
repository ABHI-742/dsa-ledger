package com.abhi.dsaledger.notify;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.auth.CurrentUser;
import com.abhi.dsaledger.insights.UserTimeZones;
import com.abhi.dsaledger.user.AppUser;
import com.abhi.dsaledger.user.AppUserRepository;
import com.abhi.dsaledger.web.ApiException;
import com.abhi.dsaledger.web.FieldErrorsException;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Notification settings and history for the signed-in user, one-click unsubscribe, and the admin delivery log. */
@RestController
public class NotificationController {

    public record Kind(NotificationType type, NotificationType.Category category, String description,
                       boolean required, boolean enabled) {
    }

    public record Settings(String email, boolean emailVerified, String timeZone, List<Kind> kinds) {
    }

    /** Both optional: a time zone (IANA name such as Asia/Kolkata), and kinds to turn on or off. */
    public record SettingsUpdate(@Size(max = 64) String timeZone, @Size(max = 20) Map<String, Boolean> enabled) {
    }

    public record Delivery(long id, Long userId, String type, String status, String recipient, String subject,
                           String reason, Instant createdAt, Instant sentAt) {
    }

    public record Unsubscribed(NotificationType type, String description) {
    }

    private final NotificationPreferences preferences;
    private final UserTimeZones zones;
    private final AppUserRepository users;
    private final JdbcTemplate jdbc;

    public NotificationController(NotificationPreferences preferences, UserTimeZones zones, AppUserRepository users,
                                  JdbcTemplate jdbc) {
        this.preferences = preferences;
        this.zones = zones;
        this.users = users;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/me/notification-settings")
    public Settings settings(@AuthenticationPrincipal Jwt jwt) {
        return settingsOf(CurrentUser.id(jwt));
    }

    /** Refuses the whole update if any part is invalid, or if it turns off a kind that is always sent. */
    @PutMapping("/api/me/notification-settings")
    @Transactional
    public Settings update(@AuthenticationPrincipal Jwt jwt,
                           @jakarta.validation.Valid @RequestBody SettingsUpdate req) {
        long userId = CurrentUser.id(jwt);
        ZoneId zone = null;
        if (req.timeZone() != null) {
            zone = UserTimeZones.parse(req.timeZone()).orElseThrow(() -> new FieldErrorsException("timeZone",
                List.of("is not a known time zone; use a region name such as Europe/Berlin or UTC")));
        }
        List<String> problems = new ArrayList<>();
        Map<String, Boolean> enabled = req.enabled() == null ? Map.of() : req.enabled();
        for (var e : enabled.entrySet()) {
            NotificationType type = NotificationType.parse(e.getKey()).orElse(null);
            if (type == null) {
                problems.add(e.getKey() + " is not a notification kind");
            } else if (e.getValue() == null) {
                problems.add(e.getKey() + " needs true or false");
            } else if (type.required() && !e.getValue()) {
                problems.add(e.getKey() + " is always sent and cannot be turned off");
            }
        }
        if (!problems.isEmpty()) {
            throw new FieldErrorsException("enabled", problems);
        }
        if (zone != null) {
            zones.set(userId, zone);
        }
        enabled.forEach((name, on) -> {
            NotificationType type = NotificationType.parse(name).orElseThrow();
            if (!type.required()) {
                preferences.set(userId, type, on);
            }
        });
        return settingsOf(userId);
    }

    /** The caller's recent notifications, newest first, with what happened to each. */
    @GetMapping("/api/me/notifications")
    public List<Delivery> mine(@AuthenticationPrincipal Jwt jwt,
                               @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return find(CurrentUser.id(jwt), null, limit);
    }

    /**
     * Turns off the kind of email an unsubscribe link names; needs no sign-in, since the link carries a per-user
     * secret. POST only, so mail scanners that open links do not unsubscribe anyone: the link in the email opens the
     * web page, which asks first, and mail clients use the List-Unsubscribe-Post header (RFC 8058) to post here.
     */
    @PostMapping("/api/notifications/unsubscribe")
    public Unsubscribed unsubscribe(@RequestParam @Size(max = 120) String token) {
        NotificationType type = preferences.unsubscribe(token)
            .orElseThrow(() -> ApiException.badRequest("this unsubscribe link is not valid"));
        return new Unsubscribed(type, type.description());
    }

    /** The delivery log across accounts, for checking that mail goes out. Recipients are personal data. */
    @GetMapping("/api/admin/notifications")
    @PreAuthorize("hasAuthority('audit:read')")
    public List<Delivery> all(@RequestParam(required = false) Long userId,
                              @RequestParam(required = false) DeliveryStatus status,
                              @RequestParam(defaultValue = "100") @Min(1) @Max(500) int limit) {
        return find(userId, status == null ? null : status.name(), limit);
    }

    public enum DeliveryStatus { PENDING, SENT, SKIPPED, FAILED }

    private Settings settingsOf(long userId) {
        AppUser user = users.findById(userId).orElseThrow(() -> ApiException.notFound("user"));
        Map<NotificationType, Boolean> on = preferences.all(userId);
        List<Kind> kinds = on.entrySet().stream()
            .map(e -> new Kind(e.getKey(), e.getKey().category(), e.getKey().description(), e.getKey().required(),
                e.getValue()))
            .toList();
        return new Settings(user.getEmail(), user.isEmailVerified(), zones.of(userId).getId(), kinds);
    }

    private List<Delivery> find(Long userId, String status, int limit) {
        return jdbc.query("""
            SELECT id, user_id, type, status, recipient, subject, reason, created_at, sent_at FROM notification
            WHERE (?::bigint IS NULL OR user_id = ?) AND (?::varchar IS NULL OR status = ?)
            ORDER BY created_at DESC, id DESC LIMIT ?
            """, (rs, i) -> new Delivery(rs.getLong(1), (Long) rs.getObject(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getString(7), rs.getTimestamp(8).toInstant(),
                instant(rs.getTimestamp(9))),
            userId, userId, status, status, limit);
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
