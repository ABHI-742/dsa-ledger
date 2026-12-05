package com.abhi.dsaledger.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.OctetSequenceKey;
import com.nimbusds.jose.jwk.gen.OctetSequenceKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;

class JwtKeysTest {

    private static DsaLedgerProperties.Jwt config(String keys, String active, boolean allowGenerated) {
        return new DsaLedgerProperties.Jwt("iss", "aud", keys, null, active, allowGenerated, Duration.ofMinutes(15),
            Duration.ofDays(14));
    }

    /** Throwaway keys use 2048 bits to keep the test fast; the service generates 3072. */
    private static RSAKey key(String kid) {
        return JwtKeys.generate(kid, 2048);
    }

    private static String sign(RSAKey key) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID())
            .type(new JOSEObjectType("at+jwt")).build(), new JWTClaimsSet.Builder().subject("1").build());
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    @Test
    void refusesToStartWithoutKeysUnlessGeneratingIsAllowed() {
        assertThatThrownBy(() -> JwtKeys.load(config(null, null, false)))
            .hasMessageContaining("No JWT signing keys").hasMessageContaining("generate-signing-key");
        JwtKeys generated = JwtKeys.load(config(null, null, true));
        assertThat(generated.active().getKeyID()).startsWith("generated-");
        assertThat(generated.activeAlgorithm()).isEqualTo(JWSAlgorithm.RS256);
        assertThat(((RSAKey) generated.active()).size()).isEqualTo(3072);
    }

    @Test
    void theGeneratorPrintsAUsableKeySetAndOnlyPublicKeysArePublished() throws Exception {
        String json = JwtKeys.newKeySetJson();
        JwtKeys keys = JwtKeys.load(config(json, null, false));
        assertThat(keys.active().isPrivate()).isTrue();
        String published = keys.publicSet().toString();
        assertThat(published).contains("\"kid\"").contains("\"kty\":\"RSA\"").contains("\"n\"")
            .doesNotContain("\"d\"").doesNotContain("\"p\"");
    }

    @Test
    void everyKeyVerifiesButOnlyTheActiveOneSigns() throws Exception {
        RSAKey old = key("old");
        RSAKey next = key("next");
        JwtKeys keys = JwtKeys.of(new JWKSet(List.of(old, next)), "next");
        assertThat(keys.active().getKeyID()).isEqualTo("next");

        var processor = SecurityConfig.jwtProcessor(keys);
        assertThat(processor.process(sign(old), null).getSubject()).as("tokens from the retiring key").isEqualTo("1");
        assertThat(processor.process(sign(next), null).getSubject()).isEqualTo("1");
        assertThatThrownBy(() -> processor.process(sign(key("stranger")), null))
            .as("a key not in the set").isNotNull();
    }

    @Test
    void weakOrUnusableKeysAreRefused() throws Exception {
        OctetSequenceKey hmac = new OctetSequenceKeyGenerator(256).keyID("hmac").generate();
        assertThatThrownBy(() -> JwtKeys.of(new JWKSet(hmac), null)).hasMessageContaining("must be an RSA key");
        assertThatThrownBy(() -> JwtKeys.of(new JWKSet(new ECKeyGenerator(Curve.P_256).keyID("ec").generate()), null))
            .hasMessageContaining("must be an RSA key");
        assertThatThrownBy(() -> JwtKeys.of(new JWKSet(key("pub").toPublicJWK()), null))
            .hasMessageContaining("no private part");
        assertThatThrownBy(() -> JwtKeys.of(new JWKSet(new RSAKeyGenerator(1024, true).keyID("small").generate()), null))
            .hasMessageContaining("under 2048 bits");
        assertThatThrownBy(() -> JwtKeys.of(new JWKSet(new RSAKeyGenerator(2048).generate()), null))
            .hasMessageContaining("needs a kid");
        RSAKey a = key("a");
        assertThatThrownBy(() -> JwtKeys.of(new JWKSet(List.of(a, key("a"))), null)).hasMessageContaining("duplicate");
        assertThatThrownBy(() -> JwtKeys.of(new JWKSet(a), "missing")).hasMessageContaining("not in the key set");
        assertThat(JwtKeys.of(new JWKSet(a), null).activeAlgorithm()).isEqualTo(JWSAlgorithm.RS256);
    }
}
