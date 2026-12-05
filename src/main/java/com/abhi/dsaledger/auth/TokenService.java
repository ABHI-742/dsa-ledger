package com.abhi.dsaledger.auth;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.config.JwtKeys;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

/**
 * Short-lived access tokens (JWT, RFC 9068 profile). The header names the algorithm (RS256), the signing key
 * ({@code kid}) and the type {@code at+jwt}, so an ID token or some other JWT signed by the same key cannot be
 * passed off as an access token. The payload:
 * <ul>
 *   <li>{@code iss}, {@code aud}: who issued it and for which API; both are checked on every request;</li>
 *   <li>{@code sub}, {@code username}, {@code role}: the user (the role is informational: authorization uses
 *       the role currently in the database);</li>
 *   <li>{@code sid}: the session (refresh-token family), so ending one session can stop its token at once;</li>
 *   <li>{@code tv}: the user's token version, raised by a password change, a role change or "log out
 *       everywhere";</li>
 *   <li>{@code pcr}: present when the user must change their password before doing anything else;</li>
 *   <li>{@code jti}, {@code iat}, {@code exp}: a unique id and the 15-minute lifetime.</li>
 * </ul>
 * The payload is only encoded, not encrypted, so it holds nothing private: no email, no password data.
 */
@Service
public class TokenService {

    public static final String SESSION_CLAIM = "sid";
    public static final String PASSWORD_CHANGE_CLAIM = "pcr";
    public static final String ID_CLAIM = "jti";
    public static final String TOKEN_TYPE = "at+jwt";

    private final JwtEncoder encoder;
    private final DsaLedgerProperties props;
    private final JwtKeys keys;

    public TokenService(JwtEncoder encoder, DsaLedgerProperties props, JwtKeys keys) {
        this.encoder = encoder;
        this.props = props;
        this.keys = keys;
    }

    public long ttlSeconds() {
        return props.jwt().ttl().toSeconds();
    }

    public String issue(TokenSubject subject, UUID sessionId) {
        Instant now = Instant.now();
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
            .issuer(props.jwt().issuer())
            .audience(List.of(props.jwt().audience()))
            .subject(String.valueOf(subject.userId()))
            .id(UUID.randomUUID().toString())
            .issuedAt(now)
            .expiresAt(now.plus(props.jwt().ttl()))
            .claim("username", subject.username())
            .claim("role", subject.role())
            .claim(TokenVersionValidator.CLAIM, subject.tokenVersion())
            .claim(SESSION_CLAIM, sessionId.toString());
        if (subject.passwordChangeRequired()) {
            claims.claim(PASSWORD_CHANGE_CLAIM, true);
        }
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.from(keys.activeAlgorithm().getName()))
            .keyId(keys.active().getKeyID()).type(TOKEN_TYPE).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
    }
}
