package com.abhi.dsaledger.auth;

import java.util.UUID;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Refuses an access token whose session was ended, whose {@code tv} claim is older than the user's current token
 * version, or whose user no longer exists. Tokens from before these claims existed have neither: no session to
 * check, and version 0.
 */
public class TokenVersionValidator implements OAuth2TokenValidator<Jwt> {

    public static final String CLAIM = "tv";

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
            String sid = jwt.getClaimAsString(TokenService.SESSION_CLAIM);
            session = sid == null ? null : UUID.fromString(sid);
        } catch (IllegalArgumentException e) {
            return ENDED;
        }
        Number claim = jwt.getClaim(CLAIM);
        int tokenVersion = claim == null ? 0 : claim.intValue();
        SessionVersions.State state = sessions.check(userId, session);
        boolean ok = !state.sessionEnded() && state.version().isPresent() && tokenVersion >= state.version().getAsInt();
        return ok ? OAuth2TokenValidatorResult.success() : ENDED;
    }
}
