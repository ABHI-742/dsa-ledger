package com.abhi.dsaledger.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.ParseException;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.StringUtils;

/**
 * The keys access tokens are signed with: RSA (RS256, RSASSA-PKCS1-v1_5 with SHA-256), each with a key ID
 * ({@code kid}) that goes into the token header. New keys are 3072 bits (NIST's size for use beyond 2030);
 * 2048-bit keys are still accepted. RS256 is the algorithm every JWT library and API gateway can verify.
 *
 * <ul>
 *   <li>One key is active and signs new tokens. Every key in the set verifies, so rotation is: add the new key,
 *       deploy; make it active, deploy; once the old key's last tokens have expired (15 minutes), remove it.</li>
 *   <li>Only the public halves are published ({@code GET /.well-known/jwks.json}), so another service can
 *       verify tokens without being able to mint them.</li>
 *   <li>Keys come from {@code JWT_SIGNING_KEYS} (a JWK Set as JSON) or {@code JWT_SIGNING_KEYS_FILE}. Without
 *       either, a key is generated at startup only if {@code JWT_ALLOW_GENERATED_KEY=true} (local runs): such a
 *       key changes on every restart and differs per replica.</li>
 * </ul>
 * Non-RSA keys (EC, symmetric), keys without a private part, keys without a kid and RSA keys under 2048 bits are
 * refused.
 */
public final class JwtKeys {

    private static final Logger log = LoggerFactory.getLogger(JwtKeys.class);

    public static final int MIN_RSA_BITS = 2048;
    public static final int NEW_RSA_BITS = 3072;

    private final JWKSet keys;
    private final JWK active;

    private JwtKeys(JWKSet keys, JWK active) {
        this.keys = keys;
        this.active = active;
    }

    public static JwtKeys load(DsaLedgerProperties.Jwt config) {
        String json = config.signingKeys();
        if (!StringUtils.hasText(json) && StringUtils.hasText(config.signingKeysFile())) {
            try {
                json = Files.readString(Path.of(config.signingKeysFile()), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("cannot read JWT_SIGNING_KEYS_FILE " + config.signingKeysFile(), e);
            }
        }
        if (!StringUtils.hasText(json)) {
            if (!config.allowGeneratedKey()) {
                throw new IllegalStateException("No JWT signing keys: set JWT_SIGNING_KEYS (or JWT_SIGNING_KEYS_FILE) "
                    + "to a JWK Set; generate one with 'java -jar app.jar generate-signing-key'. "
                    + "For local runs only, JWT_ALLOW_GENERATED_KEY=true creates a temporary key.");
            }
            JWK generated = generate("generated-" + UUID.randomUUID().toString().substring(0, 8));
            log.warn("Using a generated JWT signing key ({}): tokens stop verifying after a restart and across "
                + "replicas. Set JWT_SIGNING_KEYS outside local runs.", generated.getKeyID());
            return of(new JWKSet(generated), generated.getKeyID());
        }
        try {
            return of(JWKSet.parse(json), config.activeKeyId());
        } catch (ParseException e) {
            throw new IllegalStateException("JWT signing keys are not a valid JWK Set: " + e.getMessage(), e);
        }
    }

    /** Checks every key and picks the active one (the given kid, or the first key). */
    public static JwtKeys of(JWKSet set, String activeKeyId) {
        if (set.getKeys().isEmpty()) {
            throw new IllegalStateException("the JWT signing key set is empty");
        }
        Set<String> ids = new HashSet<>();
        for (JWK k : set.getKeys()) {
            String kid = k.getKeyID();
            if (!StringUtils.hasText(kid)) {
                throw new IllegalStateException("every JWT signing key needs a kid");
            }
            if (!ids.add(kid)) {
                throw new IllegalStateException("duplicate JWT signing key id " + kid);
            }
            if (!k.isPrivate()) {
                throw new IllegalStateException("JWT signing key " + kid + " has no private part");
            }
            if (!(k instanceof RSAKey rsa)) {
                throw new IllegalStateException("JWT signing key " + kid + " must be an RSA key (RS256), not "
                    + k.getKeyType());
            }
            if (rsa.size() < MIN_RSA_BITS) {
                throw new IllegalStateException("JWT signing key " + kid + " is RSA under " + MIN_RSA_BITS + " bits");
            }
        }
        JWK active = StringUtils.hasText(activeKeyId) ? set.getKeyByKeyId(activeKeyId) : set.getKeys().get(0);
        if (active == null) {
            throw new IllegalStateException("JWT_ACTIVE_KEY_ID " + activeKeyId + " is not in the key set");
        }
        return new JwtKeys(set, active);
    }

    /** The key that signs new tokens. */
    public JWK active() {
        return active;
    }

    public JWSAlgorithm activeAlgorithm() {
        return JWSAlgorithm.RS256;
    }

    /** All keys, private parts included: for verifying only, never to be published. */
    public JWKSet all() {
        return keys;
    }

    /** Public halves of every key: what the JWKS endpoint serves. */
    public JWKSet publicSet() {
        return keys.toPublicJWKSet();
    }

    /** The only algorithm the verifier accepts (never "none", never HMAC, never another key type). */
    public Set<JWSAlgorithm> algorithms() {
        return Set.of(JWSAlgorithm.RS256);
    }

    public static RSAKey generate(String kid) {
        return generate(kid, NEW_RSA_BITS);
    }

    public static RSAKey generate(String kid, int bits) {
        try {
            return new RSAKeyGenerator(bits).keyID(kid).keyUse(KeyUse.SIGNATURE).algorithm(JWSAlgorithm.RS256)
                .generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code java -jar app.jar generate-signing-key}: prints a new one-key JWK Set for JWT_SIGNING_KEYS. */
    public static String newKeySetJson() {
        return new JWKSet(List.of(generate("rs256-" + LocalDate.now() + "-" + UUID.randomUUID().toString()
            .substring(0, 4)))).toString(false);
    }
}
