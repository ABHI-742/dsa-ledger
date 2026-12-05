package com.abhi.dsaledger.auth;

import java.time.Instant;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.user.AppUser;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

@Service
public class TokenService {

    private final JwtEncoder encoder;
    private final DsaLedgerProperties props;

    public TokenService(JwtEncoder encoder, DsaLedgerProperties props) {
        this.encoder = encoder;
        this.props = props;
    }

    public long ttlSeconds() {
        return props.jwt().ttl().toSeconds();
    }

    public String issue(AppUser user) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
            .issuer("dsa-ledger")
            .subject(String.valueOf(user.getId()))
            .issuedAt(now)
            .expiresAt(now.plus(props.jwt().ttl()))
            .claim("username", user.getUsername())
            .claim("role", user.getRole().name())
            .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }
}
