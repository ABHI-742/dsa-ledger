package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

/** Security events are recorded with who, where and what, are visible to the user and to admins, and cannot be edited. */
class SecurityAuditIntegrationTest extends IntegrationTestBase {

    private static final String PW = "quiet-river-stone-42";

    @Test
    void accountActivityIsRecordedAndShownToTheUser() throws Exception {
        String user = "audit-" + UUID.randomUUID().toString().substring(0, 8);
        mvc.perform(jsonBody(post("/api/auth/register").header("User-Agent", "AuditTest/1.0"),
            Map.of("username", user, "password", PW))).andExpect(status().isCreated());
        mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", user, "password", "wrong-password-1")))
            .andExpect(status().isUnauthorized());
        String token = body(mvc.perform(jsonBody(post("/api/auth/login").header("X-Request-Id", "audit-req-1"),
            Map.of("username", user, "password", PW))).andExpect(status().isOk())).get("token").asString();

        JsonNode events = body(mvc.perform(auth(get("/api/me/security-events"), token)).andExpect(status().isOk()));
        List<String> types = new ArrayList<>();
        events.forEach(e -> types.add(e.get("type").asString()));
        assertThat(types).startsWith("LOGIN_SUCCEEDED").contains("REGISTERED");
        assertThat(events.get(0).get("requestId").asString()).isEqualTo("audit-req-1");
        assertThat(events.get(0).get("ip").asString()).isNotBlank();
        // The failure carries no user id (it is recorded by name, matched or not), so users see their own
        // successes and changes, and admins see failures by username.
        JsonNode failures = body(mvc.perform(auth(get("/api/admin/security-events").param("type", "LOGIN_FAILED")
            .param("limit", "500"), adminToken())).andExpect(status().isOk()));
        assertThat(failures.toString()).contains("\"username\":\"" + user + "\"");
        mvc.perform(auth(get("/api/admin/security-events"), token)).andExpect(status().isForbidden());
    }

    @Test
    void refreshTokenReuseIsRecorded() throws Exception {
        String user = "audit-" + UUID.randomUUID().toString().substring(0, 8);
        JsonNode s = body(mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", user, "password", PW))));
        String r1 = s.get("refreshToken").asString();
        mvc.perform(jsonBody(post("/api/auth/refresh"), Map.of("refreshToken", r1))).andExpect(status().isOk());
        mvc.perform(jsonBody(post("/api/auth/refresh"), Map.of("refreshToken", r1))).andExpect(status().isUnauthorized());
        Long id = jdbcForJobs.queryForObject("SELECT id FROM app_user WHERE username = ?", Long.class, user);
        assertThat(jdbcForJobs.queryForObject(
            "SELECT count(*) FROM security_event WHERE user_id = ? AND type = 'REFRESH_TOKEN_REUSE'", Integer.class, id))
            .isEqualTo(1);
    }

    @Test
    void eventsCannotBeEdited() {
        jdbcForJobs.update("INSERT INTO security_event (type, username) VALUES ('LOGIN_FAILED', 'tamper-test')");
        assertThatThrownBy(() -> jdbcForJobs.update(
            "UPDATE security_event SET type = 'LOGIN_SUCCEEDED' WHERE username = 'tamper-test'"))
            .hasMessageContaining("security_event rows cannot be modified");
    }
}
