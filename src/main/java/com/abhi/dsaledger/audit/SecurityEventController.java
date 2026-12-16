package com.abhi.dsaledger.audit;

import org.springframework.security.access.prepost.PreAuthorize;
import java.util.List;

import com.abhi.dsaledger.auth.CurrentUser;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SecurityEventController {

    private final SecurityAudit audit;

    public SecurityEventController(SecurityAudit audit) {
        this.audit = audit;
    }

    /** The caller's own account activity: logins, failures, password and session changes. */
    @GetMapping("/api/me/security-events")
    public List<SecurityAudit.Event> mine(@AuthenticationPrincipal Jwt jwt,
                                          @RequestParam(defaultValue = "50") @Min(1) @Max(200) int limit,
                                          @RequestParam(required = false) @Min(1) Long before) {
        return audit.find(CurrentUser.id(jwt), null, before, limit);
    }

    /** Audit view across accounts (admins), filterable by user and event type. */
    @GetMapping("/api/admin/security-events")
    @PreAuthorize("hasAuthority('audit:read')")
    public List<SecurityAudit.Event> all(@RequestParam(required = false) Long userId,
                                         @RequestParam(required = false) SecurityEventType type,
                                         @RequestParam(defaultValue = "100") @Min(1) @Max(500) int limit,
                                         @RequestParam(required = false) @Min(1) Long before) {
        return audit.find(userId, type == null ? null : type.name(), before, limit);
    }
}
