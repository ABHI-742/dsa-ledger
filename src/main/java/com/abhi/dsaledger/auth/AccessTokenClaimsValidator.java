package com.abhi.dsaledger.auth;

import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Checks the payload is exactly what {@link TokenService} writes, on top of the signature, issuer, audience and
 * time checks. A token that passes the signature but carries an unexpected shape (missing session, a role that
 * does not exist, a lifetime longer than this service ever issues) is refused rather than half-trusted.
 */
public class AccessTokenClaimsValidator implements OAuth2TokenValidator<Jwt> {

    private static final Set<String> ROLES = java.util.Arrays.stream(com.abhi.dsaledger.user.AppUser.Role.values())
        .map(Enum::name).collect(java.util.stream.Collectors.toUnmodifiableSet());
    private static final Duration SKEW = Duration.ofSeconds(60);

    private final Duration maxLifetime;

    public AccessTokenClaimsValidator(Duration accessTokenTtl) {
        this.maxLifetime = accessTokenTtl.plusSeconds(5);
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        List<String> problems = new ArrayList<>();
        if (jwt.getSubject() == null || !jwt.getSubject().matches("[1-9][0-9]{0,18}")) {
            problems.add("sub must be a user id");
        }
        Instant iat = jwt.getIssuedAt();
        Instant exp = jwt.getExpiresAt();
        if (iat == null || exp == null) {
            problems.add("iat and exp are required");
        } else {
            if (iat.isAfter(Instant.now().plus(SKEW))) {
                problems.add("iat is in the future");
            }
            if (Duration.between(iat, exp).compareTo(maxLifetime) > 0 || exp.isBefore(iat)) {
                problems.add("lifetime longer than this service issues");
            }
        }
        if (!(jwt.getClaims().get(TokenService.ID_CLAIM) instanceof String jti) || jti.isBlank() || jti.length() > 64) {
            problems.add("jti is required");
        }
        if (!(jwt.getClaims().get("role") instanceof String role) || !ROLES.contains(role)) {
            problems.add("role is not a known role");
        }
        if (!(jwt.getClaims().get("username") instanceof String name) || name.isBlank() || name.length() > 40) {
            problems.add("username is required");
        }
        if (!(jwt.getClaims().get(TokenVersionValidator.CLAIM) instanceof Number tv) || tv.longValue() < 0) {
            problems.add("tv is required");
        }
        if (!isUuid(jwt.getClaims().get(TokenService.SESSION_CLAIM))) {
            problems.add("sid must be a session id");
        }
        Object pcr = jwt.getClaims().get(TokenService.PASSWORD_CHANGE_CLAIM);
        if (pcr != null && !(pcr instanceof Boolean)) {
            problems.add("pcr must be a boolean");
        }
        return problems.isEmpty() ? OAuth2TokenValidatorResult.success() : OAuth2TokenValidatorResult.failure(
            new OAuth2Error(OAuth2ErrorCodes.INVALID_TOKEN, "malformed access token: " + String.join(", ", problems),
                null));
    }

    private static boolean isUuid(@Nullable Object value) {
        if (!(value instanceof String s) || s.length() != 36) {
            return false;
        }
        try {
            UUID.fromString(s);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
