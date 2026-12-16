package com.abhi.dsaledger.auth;

import org.jspecify.annotations.Nullable;

import java.util.UUID;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Refuses an access token whose session was ended, whose {@code tv} claim is older than the user's current token
 * version, or whose user no longer exists. Spring runs every validator even when an earlier one failed, so this
 * one checks the claims it reads itself rather than relying on {@link AccessTokenClaimsValidator}. The user's current state (with the role from the database) is kept on the request for the
 * authorities converter, so a request costs one lookup.
 */
public class TokenVersionValidator implements OAuth2TokenValidator<Jwt> {

    public static final String CLAIM = "tv";
    static final String STATE_ATTRIBUTE = TokenVersionValidator.class.getName() + ".state";

    private static final OAuth2TokenValidatorResult ENDED = OAuth2TokenValidatorResult.failure(
        new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN, "the session was ended; log in again", null));

    private final SessionVersions sessions;

    public TokenVersionValidator(SessionVersions sessions) {
        this.sessions = sessions;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        long userId;
        UUID session;
        try {
            userId = Long.parseLong(jwt.getSubject());
            session = UUID.fromString(jwt.getClaimAsString(TokenService.SESSION_CLAIM));
        } catch (RuntimeException e) {
            return ENDED;
        }
        if (!(jwt.getClaims().get(CLAIM) instanceof Number version)) {
            return ENDED;
        }
        int tokenVersion = version.intValue();
        SessionVersions.State state = sessions.check(userId, session);
        boolean ok = !state.sessionEnded() && state.user().isPresent()
            && tokenVersion >= state.user().get().version();
        if (ok) {
            RequestAttributes request = RequestContextHolder.getRequestAttributes();
            if (request != null) {
                request.setAttribute(STATE_ATTRIBUTE, state.user().get(), RequestAttributes.SCOPE_REQUEST);
            }
        }
        return ok ? OAuth2TokenValidatorResult.success() : ENDED;
    }

    /** The role to authorize with: the one in the database, as read while validating this request's token. */
    public static @Nullable String currentRole(Jwt jwt, SessionVersions sessions) {
        RequestAttributes request = RequestContextHolder.getRequestAttributes();
        Object state = request == null ? null : request.getAttribute(STATE_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
        if (state instanceof SessionVersions.UserState s) {
            return s.role();
        }
        return sessions.load(Long.parseLong(jwt.getSubject())).map(SessionVersions.UserState::role).orElse(null);
    }
}
