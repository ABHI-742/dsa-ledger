package com.abhi.dsaledger.auth;

import java.time.Instant;
import java.util.UUID;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

/**
 * Short-lived access tokens (JWT, HS256). Besides the user, each carries:
 * <ul>
 *   <li>{@code sid}: the session (refresh-token family) it belongs to, so ending one session can stop its access
 *       token at once;</li>
 *   <li>{@code tv}: the user's token version, raised by a password change or "log out everywhere";</li>
 *   <li>{@code pcr}: present when the user must change their password before doing anything else.</li>
 * </ul>
 */
@Service
public class TokenService {

    public static final String SESSION_CLAIM = "sid";
    public static final String PASSWORD_CHANGE_CLAIM = "pcr";

    private final JwtEncoder encoder;
    private final DsaLedgerProperties props;

    public TokenService(JwtEncoder encoder, DsaLedgerProperties props) {
        this.encoder = encoder;
        this.props = props;
    }

    public long ttlSeconds() {
        return props.jwt().ttl().toSeconds();
    }

    public String issue(TokenSubject subject, UUID sessionId) {
        Instant now = Instant.now();
        JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
            .issuer("dsa-ledger")
            .subject(String.valueOf(subject.userId()))
            .issuedAt(now)
            .expiresAt(now.plus(props.jwt().ttl()))
            .claim("username", subject.username())
            .claim("role", subject.role())
            .claim(TokenVersionValidator.CLAIM, subject.tokenVersion())
            .claim(SESSION_CLAIM, sessionId.toString());
        if (subject.passwordChangeRequired()) {
            claims.claim(PASSWORD_CHANGE_CLAIM, true);
        }
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims.build())).getTokenValue();
    }
}
