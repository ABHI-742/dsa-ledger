package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.UUID;

import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

/** Rotating refresh tokens with reuse detection, logout, and Idempotency-Key replay. */
class AuthHardeningIntegrationTest extends IntegrationTestBase {

    private JsonNode register(String prefix) throws Exception {
        String name = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        return body(mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", name, "password", "quiet-river-stone-42")))
            .andExpect(status().isCreated()));
    }

    private org.springframework.test.web.servlet.ResultActions refresh(String refreshToken) throws Exception {
        return mvc.perform(jsonBody(post("/api/auth/refresh"), Map.of("refreshToken", refreshToken)));
    }

    @Test
    void refreshRotatesTheTokenAndTheNewAccessTokenWorks() throws Exception {
        JsonNode first = register("rot");
        assertThat(first.get("expiresIn").asLong()).isEqualTo(900);
        String r1 = first.get("refreshToken").asString();
        assertThat(r1).hasSizeGreaterThanOrEqualTo(43); // 256 bits, base64url

        JsonNode second = body(refresh(r1).andExpect(status().isOk()));
        String r2 = second.get("refreshToken").asString();
        assertThat(r2).isNotEqualTo(r1);
        mvc.perform(auth(get("/api/me"), second.get("token").asString())).andExpect(status().isOk())
            .andExpect(jsonPath("$.username").value(first.get("username").asString()));
        refresh(r2).andExpect(status().isOk());
    }

    @Test
    void reusingAnOldRefreshTokenRevokesTheWholeFamily() throws Exception {
        String r1 = register("reuse").get("refreshToken").asString();
        String r2 = body(refresh(r1).andExpect(status().isOk())).get("refreshToken").asString();

        // An attacker replays the stolen r1: rejected, and the legitimate holder's r2 dies with it.
        refresh(r1).andExpect(status().isUnauthorized());
        refresh(r2).andExpect(status().isUnauthorized());
    }

    @Test
    void logoutEndsTheSessionAndOtherSessionsSurvive() throws Exception {
        JsonNode reg = register("logout");
        String laptop = reg.get("refreshToken").asString();
        String phone = body(mvc.perform(jsonBody(post("/api/auth/login"),
            Map.of("username", reg.get("username").asString(), "password", "quiet-river-stone-42")))
            .andExpect(status().isOk())).get("refreshToken").asString();

        mvc.perform(jsonBody(post("/api/auth/logout"), Map.of("refreshToken", laptop))).andExpect(status().isNoContent());
        refresh(laptop).andExpect(status().isUnauthorized());
        refresh(phone).andExpect(status().isOk());
        refresh("not-a-real-token").andExpect(status().isUnauthorized());
    }

    @Test
    void idempotencyKeyReplaysTheFirstResponseInsteadOfCreatingTwice() throws Exception {
        String token = newUser("idem");
        String key = UUID.randomUUID().toString();
        JsonNode a = body(mvc.perform(jsonBody(auth(post("/api/cohorts"), token), Map.of("name", "Night owls"))
            .header("Idempotency-Key", key)).andExpect(status().isCreated()));
        JsonNode b = body(mvc.perform(jsonBody(auth(post("/api/cohorts"), token), Map.of("name", "Night owls"))
            .header("Idempotency-Key", key)).andExpect(status().isCreated())
            .andExpect(header().string("Idempotent-Replayed", "true")));
        assertThat(b.get("id").asLong()).isEqualTo(a.get("id").asLong());
        assertThat(b.get("joinCode").asString()).isEqualTo(a.get("joinCode").asString());
        mvc.perform(auth(get("/api/cohorts"), token)).andExpect(jsonPath("$.length()").value(1));

        // Same key, different body: refused rather than silently replaying the wrong answer.
        mvc.perform(jsonBody(auth(post("/api/cohorts"), token), Map.of("name", "Early birds"))
            .header("Idempotency-Key", key)).andExpect(status().isUnprocessableEntity());
        // Keys are per user: someone else's request with the same key runs normally.
        mvc.perform(jsonBody(auth(post("/api/cohorts"), newUser("other")), Map.of("name", "Night owls"))
            .header("Idempotency-Key", key)).andExpect(status().isCreated())
            .andExpect(header().doesNotExist("Idempotent-Replayed"));
        // Without a key, a repeat creates a second cohort as before.
        mvc.perform(jsonBody(auth(post("/api/cohorts"), token), Map.of("name", "Night owls"))).andExpect(status().isCreated());
        mvc.perform(auth(get("/api/cohorts"), token)).andExpect(jsonPath("$.length()").value(2));
    }
}
