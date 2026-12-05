package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/** Password storage and upgrades, the sign-up policy, and the error format for every kind of failure. */
class LoginSecurityIntegrationTest extends IntegrationTestBase {

    private static final String PW = "quiet-river-stone-42";

    @Autowired
    JdbcTemplate jdbc;

    private static String name(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private String storedHash(String username) {
        return jdbc.queryForObject("SELECT password_hash FROM app_user WHERE lower(username) = lower(?)",
            String.class, username);
    }

    @Test
    void passwordsAreStoredWithTheirAlgorithmPrefix() throws Exception {
        String user = name("hash");
        mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", user, "password", PW)))
            .andExpect(status().isCreated());
        assertThat(storedHash(user)).startsWith("{bcrypt}$2a$04$");
    }

    @Test
    void anOldHashIsUpgradedOnTheNextSuccessfulLoginOnly() throws Exception {
        String user = name("legacy");
        String legacy = new BCryptPasswordEncoder(4).encode(PW); // as stored before hashes had a prefix
        jdbc.update("INSERT INTO app_user (username, password_hash, role) VALUES (?, ?, 'USER')", user, legacy);

        mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", user, "password", "wrong-password-1")))
            .andExpect(status().isUnauthorized());
        assertThat(storedHash(user)).as("a failed login changes nothing").isEqualTo(legacy);

        mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", user.toUpperCase(), "password", PW)))
            .andExpect(status().isOk());
        String upgraded = storedHash(user);
        assertThat(upgraded).startsWith("{bcrypt}").isNotEqualTo("{bcrypt}" + legacy);

        mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", user, "password", PW)))
            .andExpect(status().isOk());
        assertThat(storedHash(user)).as("already current: not re-hashed again").isEqualTo(upgraded);
    }

    @Test
    void unknownUserAndWrongPasswordLookTheSame() throws Exception {
        String user = name("probe");
        mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", user, "password", PW)));
        JsonNode wrongPw = body(mvc.perform(jsonBody(post("/api/auth/login"),
            Map.of("username", user, "password", "not-the-password"))).andExpect(status().isUnauthorized()));
        JsonNode noUser = body(mvc.perform(jsonBody(post("/api/auth/login"),
            Map.of("username", name("ghost"), "password", "not-the-password"))).andExpect(status().isUnauthorized()));
        assertThat(wrongPw.get("detail")).isEqualTo(noUser.get("detail"));
        assertThat(wrongPw.get("detail").asText()).isEqualTo("invalid username or password");
    }

    @Test
    void signUpEnforcesThePasswordPolicyFieldByField() throws Exception {
        String user = name("policy");
        JsonNode common = body(mvc.perform(jsonBody(post("/api/auth/register"),
            Map.of("username", user, "password", "Password123"))).andExpect(status().isBadRequest()));
        assertThat(common.get("title").asText()).isEqualTo("Validation failed");
        assertThat(common.get("errors").toString()).contains("\"field\":\"password\"").contains("is too common");
        assertThat(common.get("requestId").asText()).isNotBlank();

        JsonNode both = body(mvc.perform(jsonBody(post("/api/auth/register"),
            Map.of("username", "bad name!", "password", "short"))).andExpect(status().isBadRequest()));
        assertThat(both.get("errors").toString())
            .contains("may contain only letters").contains("must be at least 10 characters");

        mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", user, "password", user + "-secret")))
            .andExpect(jsonPath("$.errors[0].message").value("must not contain the username"));
    }

    @Test
    void usernamesAreUniqueRegardlessOfCase() throws Exception {
        String user = name("Case");
        mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", user, "password", PW)))
            .andExpect(status().isCreated());
        mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", user.toLowerCase(), "password", PW)))
            .andExpect(status().isConflict());
        // The database enforces it too, for two sign-ups racing past the existence check.
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE indexname = 'uq_app_user_username_lower'",
            Integer.class)).isEqualTo(1);
    }

    @Test
    void everyKindOfErrorIsProblemJsonWithARequestId() throws Exception {
        // No token, and a bad token: written by the security chain, not a controller.
        mvc.perform(get("/api/me")).andExpect(status().isUnauthorized())
            .andExpect(header().exists("WWW-Authenticate"))
            .andExpect(jsonPath("$.detail").value("authentication required"))
            .andExpect(jsonPath("$.requestId").isNotEmpty());
        mvc.perform(get("/api/me").header("Authorization", "Bearer not-a-jwt")).andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.detail").value("the access token is invalid or expired"));
        // Wrong role.
        mvc.perform(auth(get("/api/admin/jobs"), newUser("plain"))).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.detail").value("not allowed")).andExpect(jsonPath("$.requestId").isNotEmpty());
        // Spring MVC's own errors.
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content("{not json"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.requestId").isNotEmpty());
        mvc.perform(put("/api/auth/login").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isMethodNotAllowed()).andExpect(jsonPath("$.requestId").isNotEmpty());
        mvc.perform(post("/api/auth/login").contentType(MediaType.TEXT_PLAIN).content("x"))
            .andExpect(status().isUnsupportedMediaType()).andExpect(jsonPath("$.requestId").isNotEmpty());
        mvc.perform(get("/api/problems").param("page", "abc"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.requestId").isNotEmpty());
        // Unknown paths under /api need a token first (no endpoint discovery without one), then 404.
        mvc.perform(get("/api/no-such-endpoint")).andExpect(status().isUnauthorized());
        mvc.perform(auth(get("/api/no-such-endpoint"), newUser("lost")))
            .andExpect(status().isNotFound()).andExpect(jsonPath("$.requestId").isNotEmpty());
    }
}
