package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.ResultActions;

/** Per-account backoff after repeated wrong passwords (short locks here so the test can wait one out). */
@TestPropertySource(properties = {"dsaledger.login-protection.max-failures=3",
    "dsaledger.login-protection.lock-base=PT1S", "dsaledger.login-protection.lock-max=PT2S"})
class LoginProtectionIntegrationTest extends IntegrationTestBase {

    private static final String PW = "quiet-river-stone-42";

    private String register() throws Exception {
        String user = "lock-" + UUID.randomUUID().toString().substring(0, 8);
        mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", user, "password", PW)))
            .andExpect(status().isCreated());
        return user;
    }

    private ResultActions login(String user, String password) throws Exception {
        return mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", user, "password", password)));
    }

    @Test
    void repeatedFailuresLockTheAccountEvenAgainstTheRightPasswordThenTheLockExpires() throws Exception {
        String user = register();
        for (int i = 0; i < 4; i++) { // 3 free failures, the 4th sets the first lock
            login(user, "wrong-password-" + i).andExpect(status().isUnauthorized());
        }
        // Locked: the password is not even checked, so a correct guess now is indistinguishable from a wrong one.
        JsonNode locked = body(login(user.toUpperCase(), PW).andExpect(status().isTooManyRequests())
            .andExpect(header().string("Retry-After", "1")));
        assertThat(locked.get("detail").asText()).isEqualTo("too many failed logins for this account; retry later");
        assertThat(locked.get("requestId").asText()).isNotBlank();

        Thread.sleep(1_100);
        login(user, PW).andExpect(status().isOk());
        // Success cleared the count: three more failures are free again.
        for (int i = 0; i < 3; i++) {
            login(user, "wrong-again-" + i).andExpect(status().isUnauthorized());
        }
        login(user, PW).andExpect(status().isOk());
    }

    @Test
    void locksDoubleUpToTheCap() throws Exception {
        String user = register();
        for (int i = 0; i < 4; i++) {
            login(user, "wrong-password-" + i).andExpect(status().isUnauthorized());
        }
        Thread.sleep(1_100); // first lock (1 s) over; the next failure locks for 2 s (the cap)
        login(user, "wrong-password-x").andExpect(status().isUnauthorized());
        login(user, PW).andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "2"));
    }

    @Test
    void unknownNamesLockTheSameWaySoLockoutRevealsNothing() throws Exception {
        String ghost = "ghost-" + UUID.randomUUID().toString().substring(0, 8);
        for (int i = 0; i < 4; i++) {
            login(ghost, "wrong-password-" + i).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.detail").value("invalid username or password"));
        }
        login(ghost, "anything-at-all").andExpect(status().isTooManyRequests())
            .andExpect(jsonPath("$.detail").value("too many failed logins for this account; retry later"));
    }
}
