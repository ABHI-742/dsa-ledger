package com.abhi.dsaledger;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.Optional;

import com.abhi.dsaledger.sync.LeetCodeClient;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** Linking someone else's LeetCode account must not import their submissions. */
@TestPropertySource(properties = "dsaledger.leetcode.require-ownership=true")
class LeetCodeOwnershipIntegrationTest extends IntegrationTestBase {

    @MockitoBean
    LeetCodeClient leetCode;

    @Test
    void aLinkedAccountSyncsOnlyAfterItsProfileShowsTheCode() throws Exception {
        String token = newUser("own");
        JsonNode linked = body(mvc.perform(auth(jsonBody(put("/api/me/leetcode"), Map.of("username", "top_player")),
            token)).andExpect(status().isOk()).andExpect(jsonPath("$.leetcodeVerified").value(false)));
        String code = linked.get("leetcodeVerificationCode").asText();
        org.assertj.core.api.Assertions.assertThat(code).startsWith("dsa-ledger-");

        mvc.perform(auth(post("/api/me/sync"), token)).andExpect(status().isConflict());
        when(leetCode.aboutMe(eq("top_player"))).thenReturn(Optional.of("Competitive programmer"));
        mvc.perform(auth(post("/api/me/leetcode/verify"), token)).andExpect(status().isConflict());

        when(leetCode.aboutMe(eq("top_player"))).thenReturn(Optional.of("Competitive programmer " + code));
        mvc.perform(auth(post("/api/me/leetcode/verify"), token)).andExpect(status().isOk())
            .andExpect(jsonPath("$.leetcodeVerified").value(true))
            .andExpect(jsonPath("$.leetcodeVerificationCode").isEmpty());
        mvc.perform(auth(post("/api/me/sync"), token)).andExpect(status().isAccepted());

        // Linking a different account starts over.
        mvc.perform(auth(jsonBody(put("/api/me/leetcode"), Map.of("username", "someone_else")), token))
            .andExpect(status().isOk()).andExpect(jsonPath("$.leetcodeVerified").value(false));
    }
}
