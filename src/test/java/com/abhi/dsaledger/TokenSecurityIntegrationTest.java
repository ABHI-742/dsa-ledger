package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import com.abhi.dsaledger.config.JwtKeys;
import tools.jackson.databind.JsonNode;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.PlainHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Header and payload checks on access tokens, the public key endpoint, and the role taken from the database. */
class TokenSecurityIntegrationTest extends IntegrationTestBase {

    @Autowired
    JwtKeys keys;

    /** The claims of a real, valid token for a fresh user, ready to be altered. */
    private JWTClaimsSet realClaims() throws Exception {
        return SignedJWT.parse(newUser("tok")).getJWTClaimsSet();
    }

    private String sign(JWTClaimsSet claims, Consumer<JWSHeader.Builder> header, RSAKey key) throws Exception {
        JWSHeader.Builder h = new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID())
            .type(new JOSEObjectType("at+jwt"));
        header.accept(h);
        SignedJWT jwt = new SignedJWT(h.build(), claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    private String sign(JWTClaimsSet claims) throws Exception {
        return sign(claims, h -> { }, (RSAKey) keys.active());
    }

    private void refused(String token) throws Exception {
        mvc.perform(auth(get("/api/me"), token)).andExpect(status().isUnauthorized());
    }

    @Test
    void tokensAreRs256WithAKeyIdTypeIssuerAudienceAndNoPrivateData() throws Exception {
        String token = newUser("tok");
        SignedJWT jwt = SignedJWT.parse(token);
        assertThat(jwt.getHeader().getAlgorithm()).isEqualTo(JWSAlgorithm.RS256);
        assertThat(jwt.getHeader().getKeyID()).isEqualTo(keys.active().getKeyID());
        assertThat(jwt.getHeader().getType().getType()).isEqualTo("at+jwt");
        JWTClaimsSet c = jwt.getJWTClaimsSet();
        assertThat(c.getIssuer()).isEqualTo("dsa-ledger");
        assertThat(c.getAudience()).containsExactly("dsa-ledger-api");
        assertThat(c.getJWTID()).isNotBlank();
        assertThat(c.getClaims().keySet()).containsExactlyInAnyOrder("iss", "aud", "sub", "jti", "iat", "exp",
            "username", "role", "tv", "sid");
        // Re-signing the unchanged payload with the real key is accepted: the cases below fail for what they change.
        mvc.perform(auth(get("/api/me"), sign(c))).andExpect(status().isOk());
    }

    @Test
    void theJwksEndpointPublishesOnlyPublicKeys() throws Exception {
        JsonNode jwks = body(mvc.perform(get("/.well-known/jwks.json")).andExpect(status().isOk())
            .andExpect(header().string("Cache-Control", "max-age=300, public")));
        assertThat(jwks.get("keys").get(0).get("kid").asString()).isEqualTo(keys.active().getKeyID());
        assertThat(jwks.get("keys").get(0).get("kty").asString()).isEqualTo("RSA");
        assertThat(jwks.get("keys").get(0).get("alg").asString()).isEqualTo("RS256");
        assertThat(jwks.get("keys").get(0).has("d")).as("private part").isFalse();
    }

    @Test
    void wrongIssuerAudienceTypeOrKeyIsRefused() throws Exception {
        JWTClaimsSet c = realClaims();
        refused(sign(new JWTClaimsSet.Builder(c).issuer("someone-else").build()));
        refused(sign(new JWTClaimsSet.Builder(c).audience("another-api").build()));
        refused(sign(new JWTClaimsSet.Builder(c).audience((String) null).build()));
        refused(sign(c, h -> h.type(JOSEObjectType.JWT), (RSAKey) keys.active()));
        refused(sign(c, h -> h.type(null), (RSAKey) keys.active()));
        refused(sign(c, h -> { }, JwtKeys.generate(keys.active().getKeyID(), 2048))); // right kid, wrong key
        refused(sign(c, h -> h.keyID("unknown-kid"), JwtKeys.generate("unknown-kid", 2048)));
    }

    @Test
    void algorithmTricksAreRefused() throws Exception {
        JWTClaimsSet c = realClaims();
        // alg "none": an unsigned token
        refused(new PlainJWT(new PlainHeader.Builder().type(new JOSEObjectType("at+jwt")).build(), c).serialize());
        // HS256 keyed with the public key's bytes (the classic confusion between HMAC and public-key algorithms)
        byte[] publicBytes = keys.active().toPublicJWK().toJSONString().getBytes();
        SignedJWT hmac = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID(keys.active().getKeyID())
            .type(new JOSEObjectType("at+jwt")).build(), c);
        hmac.sign(new MACSigner(java.util.Arrays.copyOf(publicBytes, Math.max(32, publicBytes.length))));
        refused(hmac.serialize());
        // a different key type: ES256 with an EC key carrying the active kid
        com.nimbusds.jose.jwk.ECKey ec = new com.nimbusds.jose.jwk.gen.ECKeyGenerator(com.nimbusds.jose.jwk.Curve.P_256)
            .keyID(keys.active().getKeyID()).generate();
        SignedJWT es = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(ec.getKeyID())
            .type(new JOSEObjectType("at+jwt")).build(), c);
        es.sign(new com.nimbusds.jose.crypto.ECDSASigner(ec));
        refused(es.serialize());
        // a valid signature with the payload changed afterwards
        String[] parts = sign(c).split("\\.");
        String forged = Base64.getUrlEncoder().withoutPadding().encodeToString(
            new JWTClaimsSet.Builder(c).claim("role", "ADMIN").build().toString().getBytes());
        refused(parts[0] + "." + forged + "." + parts[2]);
    }

    @Test
    void malformedPayloadsAreRefusedEvenWithAValidSignature() throws Exception {
        JWTClaimsSet c = realClaims();
        refused(sign(new JWTClaimsSet.Builder(c).claim("sid", null).build()));
        refused(sign(new JWTClaimsSet.Builder(c).claim("sid", "not-a-uuid").build()));
        refused(sign(new JWTClaimsSet.Builder(c).claim("tv", null).build()));
        refused(sign(new JWTClaimsSet.Builder(c).claim("tv", "0").build()));
        refused(sign(new JWTClaimsSet.Builder(c).claim("role", "SUPERUSER").build()));
        refused(sign(new JWTClaimsSet.Builder(c).claim("username", null).build()));
        refused(sign(new JWTClaimsSet.Builder(c).claim("pcr", "yes").build()));
        refused(sign(new JWTClaimsSet.Builder(c).jwtID(null).build()));
        refused(sign(new JWTClaimsSet.Builder(c).subject("abc").build()));
        refused(sign(new JWTClaimsSet.Builder(c).subject("0").build()));
        Date iat = c.getIssueTime();
        refused(sign(new JWTClaimsSet.Builder(c).expirationTime(new Date(iat.getTime() + 24 * 3600_000L)).build()));
        refused(sign(new JWTClaimsSet.Builder(c).issueTime(new Date(System.currentTimeMillis() + 3600_000L))
            .expirationTime(new Date(System.currentTimeMillis() + 3700_000L)).build()));
        refused(sign(new JWTClaimsSet.Builder(c).expirationTime(new Date(System.currentTimeMillis() - 120_000L))
            .build()));
    }

    @Test
    void authorizationUsesTheRoleInTheDatabaseNotTheOneInTheToken() throws Exception {
        // A correctly signed token that claims ADMIN for a plain user still gets 403 on admin endpoints.
        JWTClaimsSet c = realClaims();
        String claimsAdmin = sign(new JWTClaimsSet.Builder(c).claim("role", "ADMIN").build());
        mvc.perform(auth(get("/api/admin/jobs/stats"), claimsAdmin)).andExpect(status().isForbidden());
    }

    @Test
    void aRoleChangeTakesEffectOnTheNextRequest() throws Exception {
        String user = "promo-" + UUID.randomUUID().toString().substring(0, 8);
        JsonNode session = body(mvc.perform(jsonBody(post("/api/auth/register"),
            Map.of("username", user, "password", "quiet-river-stone-42"))).andExpect(status().isCreated()));
        long id = jdbcForJobs.queryForObject("SELECT id FROM app_user WHERE username = ?", Long.class, user);
        String admin = adminToken();

        mvc.perform(auth(jsonBody(put("/api/admin/users/" + id + "/role"), Map.of("role", "ADMIN")), admin))
            .andExpect(status().isOk()).andExpect(jsonPath("$.role").value("ADMIN"));
        // The old token stops working; a refresh (the refresh token is still valid) carries the new role.
        mvc.perform(auth(get("/api/me"), session.get("token").asString())).andExpect(status().isUnauthorized());
        JsonNode promoted = body(mvc.perform(jsonBody(post("/api/auth/refresh"),
            Map.of("refreshToken", session.get("refreshToken").asString()))).andExpect(status().isOk()));
        assertThat(promoted.get("role").asString()).isEqualTo("ADMIN");
        mvc.perform(auth(get("/api/admin/jobs/stats"), promoted.get("token").asString())).andExpect(status().isOk());

        mvc.perform(auth(jsonBody(put("/api/admin/users/" + id + "/role"), Map.of("role", "USER")), admin))
            .andExpect(status().isOk());
        mvc.perform(auth(get("/api/admin/jobs/stats"), promoted.get("token").asString()))
            .andExpect(status().isUnauthorized());
        assertThat(jdbcForJobs.queryForObject(
            "SELECT count(*) FROM security_event WHERE user_id = ? AND type = 'ROLE_CHANGED'", Integer.class, id))
            .isEqualTo(2);

        mvc.perform(auth(jsonBody(put("/api/admin/users/" + id + "/role"), Map.of("role", "ADMIN")),
            promoted.get("token").asString())).andExpect(status().isUnauthorized());
        mvc.perform(auth(jsonBody(put("/api/admin/users/999999999/role"), Map.of("role", "ADMIN")), admin))
            .andExpect(status().isNotFound());
        assertThat(List.of()).isEmpty();
    }
}
