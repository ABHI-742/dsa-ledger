package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

/** Changing the password needs the current one, follows the policy, and ends every session of the account. */
class PasswordChangeIntegrationTest extends IntegrationTestBase {

    private static final String PW = "quiet-river-stone-42";
    private static final String NEW_PW = "amber-valley-lantern-7";

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    JwtEncoder jwtEncoder;

    private JsonNode loginBody(String user, String password) throws Exception {
        return body(mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", user, "password", password)))
            .andExpect(status().isOk()));
    }

    private JsonNode change(String token, String current, String next, int expectedStatus) throws Exception {
        return body(mvc.perform(auth(jsonBody(post("/api/me/password"),
            Map.of("currentPassword", current, "newPassword", next)), token)).andExpect(status().is(expectedStatus)));
    }

    @Test
    void aPasswordChangeEndsEverySessionAndStartsAFreshOne() throws Exception {
        String user = "pwc-" + UUID.randomUUID().toString().substring(0, 8);
        JsonNode laptop = body(mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", user, "password", PW)))
            .andExpect(status().isCreated()));
        JsonNode phone = loginBody(user, PW);

        JsonNode fresh = change(laptop.get("token").asText(), PW, NEW_PW, 200);

        // Every earlier access token stops working at once, not when it expires...
        for (JsonNode old : new JsonNode[] {laptop, phone}) {
            mvc.perform(auth(get("/api/me"), old.get("token").asText())).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("the access token is invalid or expired"));
            // ...and so does every earlier refresh token.
            mvc.perform(jsonBody(post("/api/auth/refresh"), Map.of("refreshToken", old.get("refreshToken").asText())))
                .andExpect(status().isUnauthorized());
        }
        // The session returned by the change works, including its refresh token.
        mvc.perform(auth(get("/api/me"), fresh.get("token").asText())).andExpect(status().isOk());
        JsonNode refreshed = body(mvc.perform(jsonBody(post("/api/auth/refresh"),
            Map.of("refreshToken", fresh.get("refreshToken").asText()))).andExpect(status().isOk()));
        mvc.perform(auth(get("/api/me"), refreshed.get("token").asText())).andExpect(status().isOk());

        mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", user, "password", PW)))
            .andExpect(status().isUnauthorized());
        loginBody(user, NEW_PW);
        assertThat(jdbc.queryForObject("SELECT token_version FROM app_user WHERE username = ?", Integer.class, user))
            .isEqualTo(1);
    }

    @Test
    void theCurrentPasswordIsRequiredAndTheNewOneMustPassThePolicy() throws Exception {
        String token = newUser("pwc");
        JsonNode wrong = change(token, "not-my-password", NEW_PW, 400);
        assertThat(wrong.get("title").asText()).isEqualTo("Validation failed");
        assertThat(wrong.get("errors").get(0).get("field").asText()).isEqualTo("currentPassword");
        assertThat(wrong.get("errors").get(0).get("message").asText()).isEqualTo("is incorrect");

        JsonNode weak = change(token, PW, "Dragon2024!!", 400);
        assertThat(weak.get("errors").toString()).contains("\"field\":\"newPassword\"").contains("is too common");
        JsonNode same = change(token, PW, PW, 400);
        assertThat(same.get("errors").toString()).contains("must be different from the current password");

        // Nothing changed: the original token and password still work.
        mvc.perform(auth(get("/api/me"), token)).andExpect(status().isOk());
        loginBody(usernameOf(token), PW);

        mvc.perform(jsonBody(post("/api/me/password"), Map.of("currentPassword", PW, "newPassword", NEW_PW)))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void wrongCurrentPasswordsCountTowardsTheAccountBackoff() throws Exception {
        String token = newUser("pwc");
        for (int i = 0; i < 6; i++) { // 5 free failures, the 6th sets a lock
            change(token, "guess-number-" + i, NEW_PW, 400);
        }
        change(token, PW, NEW_PW, 429);
    }

    @Test
    void tokensIssuedBeforeVersionsExistedStillWorkUntilTheFirstChange() throws Exception {
        String token = newUser("legacy-tv");
        long id = jdbc.queryForObject("SELECT id FROM app_user WHERE username = ?", Long.class, usernameOf(token));
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder().issuer("dsa-ledger").subject(String.valueOf(id))
            .issuedAt(now).expiresAt(now.plusSeconds(300)).claim("username", usernameOf(token)).claim("role", "USER")
            .build(); // no "tv" claim
        String legacy = jwtEncoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
            .getTokenValue();
        mvc.perform(auth(get("/api/me"), legacy)).andExpect(status().isOk());
        change(token, PW, NEW_PW, 200);
        mvc.perform(auth(get("/api/me"), legacy)).andExpect(status().isUnauthorized());
    }
}
