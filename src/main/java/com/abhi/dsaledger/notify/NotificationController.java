package com.abhi.dsaledger.notify;

import org.jspecify.annotations.Nullable;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.audit.SecurityEventType;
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
import org.springframework.jdbc.core.simple.JdbcClient;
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

    public record Settings(@Nullable String email, boolean emailVerified, String timeZone, List<Kind> kinds) {
    }

    /** Both optional: a time zone (IANA name such as Asia/Kolkata), and kinds to turn on or off. */
    public record SettingsUpdate(@Size(max = 64) String timeZone, @Size(max = 20) Map<String, Boolean> enabled) {
    }

    public record Delivery(long id, @Nullable Long userId, String type, String status, @Nullable String recipient,
                           @Nullable String subject, @Nullable String reason, Instant createdAt,
                           @Nullable Instant sentAt) {
    }

    public record Unsubscribed(NotificationType type, String description) {
    }

    private final NotificationPreferences preferences;
    private final UserTimeZones zones;
    private final AppUserRepository users;
    private final JdbcClient jdbc;
    private final SecurityAudit audit;

    public NotificationController(NotificationPreferences preferences, UserTimeZones zones, AppUserRepository users,
                                  JdbcClient jdbc, SecurityAudit audit) {
        this.audit = audit;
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
        Map<NotificationType, Boolean> before = preferences.all(userId);
        Map<String, Boolean> changed = new java.util.TreeMap<>();
        enabled.forEach((name, on) -> {
            NotificationType type = NotificationType.parse(name).orElseThrow();
            if (!type.required()) {
                preferences.set(userId, type, on);
                if (!on.equals(before.get(type))) {
                    changed.put(type.name(), on);
                }
            }
        });
        if (!changed.isEmpty()) {
            // Turning messages off is a step an intruder might take; the owner can see it in their security log.
            audit.record(SecurityEventType.NOTIFICATIONS_CHANGED, userId, null, Map.of("enabled", changed));
        }
        return settingsOf(userId);
    }

    /** The caller's recent notifications, newest first, with what happened to each. */
    @GetMapping("/api/me/notifications")
    public List<Delivery> mine(@AuthenticationPrincipal Jwt jwt,
                               @RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit,
                               @RequestParam(required = false) @Min(1) Long before) {
        return find(CurrentUser.id(jwt), null, before, limit);
    }

    /**
     * Turns off the kind of email an unsubscribe link names; needs no sign-in, since the link carries a per-user
     * secret. POST only, so mail scanners that open links do not unsubscribe anyone: the link in the email opens the
     * web page, which asks first, and mail clients use the List-Unsubscribe-Post header (RFC 8058) to post here.
     */
    @PostMapping("/api/notifications/unsubscribe")
    public Unsubscribed unsubscribe(@RequestParam @Size(max = 160) String token) {
        // The token may come in the URL (mail clients, RFC 8058, can only post to the List-Unsubscribe URL) or as a
        // form field in the body, which the web page uses so that proxies do not log it.
        NotificationType type = preferences.unsubscribe(token)
            .orElseThrow(() -> ApiException.badRequest("this unsubscribe link is not valid"));
        return new Unsubscribed(type, type.description());
    }

    /** The delivery log across accounts, for checking that mail goes out. Recipients are personal data. */
    @GetMapping("/api/admin/notifications")
    @PreAuthorize("hasAuthority('audit:read')")
    public List<Delivery> all(@RequestParam(required = false) Long userId,
                              @RequestParam(required = false) DeliveryStatus status,
                              @RequestParam(defaultValue = "100") @Min(1) @Max(500) int limit,
                              @RequestParam(required = false) @Min(1) Long before) {
        return find(userId, status == null ? null : status.name(), before, limit);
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

    /** Newest first; {@code before} is the id of the last row of the previous page (keyset paging). */
    private List<Delivery> find(@Nullable Long userId, @Nullable String status, @Nullable Long before, int limit) {
        return jdbc.sql("""
            SELECT id, user_id, type, status, recipient, subject, reason, created_at, sent_at FROM notification
            WHERE channel = 'EMAIL' AND (?::bigint IS NULL OR user_id = ?) AND (?::varchar IS NULL OR status = ?)
              AND (?::bigint IS NULL OR id < ?)
            ORDER BY id DESC LIMIT ?
            """).param(userId).param(userId).param(status).param(status).param(before).param(before).param(limit).query((rs, i) -> new Delivery(rs.getLong(1), (Long) rs.getObject(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getString(7), rs.getTimestamp(8).toInstant(),
                instant(rs.getTimestamp(9)))).list();
    }

    private static @Nullable Instant instant(@Nullable Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
