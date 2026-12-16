package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.UUID;

import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

/** Session list, ending one session, all others, or all of them; each takes effect on access tokens at once. */
class SessionsIntegrationTest extends IntegrationTestBase {

    private static final String PW = "quiet-river-stone-42";

    private JsonNode login(String user, String userAgent) throws Exception {
        return body(mvc.perform(jsonBody(post("/api/auth/login").header("User-Agent", userAgent),
            Map.of("username", user, "password", PW))).andExpect(status().isOk()));
    }

    private String register() throws Exception {
        String user = "sess-" + UUID.randomUUID().toString().substring(0, 8);
        mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", user, "password", PW)))
            .andExpect(status().isCreated());
        return user;
    }

    private void works(JsonNode session) throws Exception {
        mvc.perform(auth(get("/api/me"), session.get("token").asString())).andExpect(status().isOk());
    }

    private void ended(JsonNode session) throws Exception {
        mvc.perform(auth(get("/api/me"), session.get("token").asString())).andExpect(status().isUnauthorized());
        mvc.perform(jsonBody(post("/api/auth/refresh"), Map.of("refreshToken", session.get("refreshToken").asString())))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void listsSessionsWithWhereTheyCameFromAndEndsOneAtOnce() throws Exception {
        String user = register(); // registration is a session too
        JsonNode laptop = login(user, "Laptop Browser");
        JsonNode phone = login(user, "Phone App");

        JsonNode list = body(mvc.perform(auth(get("/api/me/sessions"), laptop.get("token").asString()))
            .andExpect(status().isOk()));
        assertThat(list).hasSize(3);
        assertThat(list.toString()).contains("Laptop Browser").contains("Phone App");
        JsonNode phoneRow = null;
        for (JsonNode s : list) {
            if ("Phone App".equals(s.get("userAgent").asString())) {
                phoneRow = s;
            }
            assertThat(s.get("current").asBoolean()).isEqualTo("Laptop Browser".equals(s.get("userAgent").asString()));
        }

        mvc.perform(auth(delete("/api/me/sessions/" + phoneRow.get("id").asString()), laptop.get("token").asString()))
            .andExpect(status().isNoContent());
        ended(phone); // its access token is refused immediately, not in 15 minutes
        works(laptop);
        mvc.perform(auth(delete("/api/me/sessions/" + UUID.randomUUID()), laptop.get("token").asString()))
            .andExpect(status().isNotFound());
    }

    @Test
    void anotherUsersSessionCannotBeEnded() throws Exception {
        JsonNode mine = login(register(), "Mine");
        JsonNode theirs = login(register(), "Theirs");
        JsonNode theirList = body(mvc.perform(auth(get("/api/me/sessions"), theirs.get("token").asString())));
        String theirId = theirList.get(0).get("id").asString();
        mvc.perform(auth(delete("/api/me/sessions/" + theirId), mine.get("token").asString()))
            .andExpect(status().isNotFound());
        works(theirs);
    }

    @Test
    void endingOtherSessionsKeepsThisOne() throws Exception {
        String user = register();
        JsonNode a = login(user, "A");
        JsonNode b = login(user, "B");
        JsonNode c = login(user, "C");
        JsonNode result = body(mvc.perform(auth(delete("/api/me/sessions"), a.get("token").asString()))
            .andExpect(status().isOk()));
        assertThat(result.get("endedSessions").asInt()).isEqualTo(3); // b, c and the registration session
        ended(b);
        ended(c);
        works(a);
    }

    @Test
    void logOutEverywhereEndsThisSessionToo() throws Exception {
        String user = register();
        JsonNode a = login(user, "A");
        JsonNode b = login(user, "B");
        mvc.perform(auth(delete("/api/me/sessions").param("all", "true"), a.get("token").asString()))
            .andExpect(status().isOk());
        ended(a);
        ended(b);
        works(login(user, "A again"));
    }

    @Test
    void logoutStopsTheAccessTokenAtOnce() throws Exception {
        JsonNode s = login(register(), "A");
        mvc.perform(jsonBody(post("/api/auth/logout"), Map.of("refreshToken", s.get("refreshToken").asString())))
            .andExpect(status().isNoContent());
        ended(s);
    }
}
