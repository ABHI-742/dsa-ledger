package com.abhi.dsaledger.auth;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.audit.SecurityEventType;
import com.abhi.dsaledger.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** The caller's sessions (one per login, across devices), and ending one, all others, or all of them. */
@RestController
@RequestMapping("/api/me/sessions")
public class SessionController {

    /** {@code expiresAt}: when the session ends at the latest (its absolute limit), however often it refreshes. */
    public record SessionView(UUID id, Instant startedAt, @Nullable Instant lastUsedAt, @Nullable String ip,
                              @Nullable String userAgent, @Nullable Instant expiresAt, boolean current) {
    }

    public record Ended(int endedSessions) {
    }

    private final RefreshTokenService refreshTokens;
    private final CredentialService credentials;
    private final SecurityAudit audit;

    public SessionController(RefreshTokenService refreshTokens, CredentialService credentials, SecurityAudit audit) {
        this.refreshTokens = refreshTokens;
        this.credentials = credentials;
        this.audit = audit;
    }

    @GetMapping
    public List<SessionView> list(@AuthenticationPrincipal Jwt jwt) {
        UUID current = currentSession(jwt);
        return refreshTokens.sessions(CurrentUser.id(jwt)).stream()
            .map(s -> new SessionView(s.id(), s.startedAt(), s.lastUsedAt(), s.ip(), s.userAgent(), s.expiresAt(),
                s.id().equals(current)))
            .toList();
    }

    /** Ends one session (for example a lost phone). Its access token stops working at once. */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void end(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        long userId = CurrentUser.id(jwt);
        if (!refreshTokens.revokeSession(userId, id)) {
            throw ApiException.notFound("session");
        }
        audit.record(SecurityEventType.SESSION_ENDED, userId, jwt.getClaimAsString("username"),
            Map.of("session", id.toString()));
    }

    /**
     * Without {@code all}: ends every session except this one. With {@code all=true}: logs out everywhere, this
     * session included, and also invalidates access tokens that predate session tracking.
     */
    @DeleteMapping
    public Ended endMany(@AuthenticationPrincipal Jwt jwt, @RequestParam(defaultValue = "false") boolean all) {
        long userId = CurrentUser.id(jwt);
        String username = jwt.getClaimAsString("username");
        if (all) {
            int n = credentials.endAllSessions(userId).sessions();
            audit.record(SecurityEventType.ALL_SESSIONS_ENDED, userId, username, Map.of("endedSessions", n));
            return new Ended(n);
        }
        int n = refreshTokens.revokeAllExcept(userId, currentSession(jwt));
        audit.record(SecurityEventType.OTHER_SESSIONS_ENDED, userId, username, Map.of("endedSessions", n));
        return new Ended(n);
    }

    private static @Nullable UUID currentSession(Jwt jwt) {
        String sid = jwt.getClaimAsString(TokenService.SESSION_CLAIM);
        return sid == null ? null : UUID.fromString(sid);
    }
}
