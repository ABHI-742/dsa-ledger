package com.abhi.dsaledger;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.sync.LeetCodeClient;
import com.abhi.dsaledger.sync.LeetCodeClient.AcceptedSubmission;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** The LeetCode client is replaced by a mock: the sync logic and SQL run for real, the network does not. */
class SyncIntegrationTest extends IntegrationTestBase {

    @MockitoBean
    LeetCodeClient leetCode;

    @Test
    void syncRecordsCatalogMatchesOnceAndKeepsTheEarliestAcceptance() throws Exception {
        String token = newUser("sync");
        mvc.perform(jsonBody(auth(post("/api/me/sync"), token), Map.of())).andExpect(status().isBadRequest());

        mvc.perform(jsonBody(auth(put("/api/me/leetcode"), token), Map.of("username", "lc_handle")))
            .andExpect(status().isOk()).andExpect(jsonPath("$.leetcodeUsername").value("lc_handle"));

        Instant first = Instant.parse("2026-11-01T10:00:00Z");
        Instant later = Instant.parse("2026-11-05T10:00:00Z");
        when(leetCode.recentAccepted(eq("lc_handle"), anyInt())).thenReturn(List.of(
            new AcceptedSubmission("two-sum", "Two Sum", later),
            new AcceptedSubmission("two-sum", "Two Sum", first),
            new AcceptedSubmission("edit-distance", "Edit Distance", later),
            new AcceptedSubmission("not-in-our-catalog", "Something Else", later)));

        mvc.perform(auth(post("/api/me/sync"), token)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("OK"))
            .andExpect(jsonPath("$.fetched").value(3))
            .andExpect(jsonPath("$.matched").value(2))
            .andExpect(jsonPath("$.newlySolved").value(2));

        mvc.perform(auth(get("/api/me/solved"), token))
            .andExpect(jsonPath("$.length()").value(2))
            .andExpect(jsonPath("$[?(@.slug=='two-sum')].solvedAt").value("2026-11-01T10:00:00Z"))
            .andExpect(jsonPath("$[0].source").value("LEETCODE"));

        // A second sync with the same data changes nothing.
        mvc.perform(auth(post("/api/me/sync"), token)).andExpect(jsonPath("$.newlySolved").value(0));
        mvc.perform(auth(get("/api/me"), token))
            .andExpect(jsonPath("$.syncStatus").value("OK"))
            .andExpect(jsonPath("$.lastSyncedAt").exists())
            .andExpect(jsonPath("$.solved").value(2));
    }

    @Test
    void failedSyncIsRecordedOnTheProfile() throws Exception {
        String token = newUser("syncfail");
        mvc.perform(jsonBody(auth(put("/api/me/leetcode"), token), Map.of("username", "ghost_user")))
            .andExpect(status().isOk());
        when(leetCode.recentAccepted(eq("ghost_user"), anyInt()))
            .thenThrow(new LeetCodeClient.LeetCodeException("LeetCode: That user does not exist."));

        mvc.perform(auth(post("/api/me/sync"), token)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("FAILED"))
            .andExpect(jsonPath("$.error").value("LeetCode: That user does not exist."));
        mvc.perform(auth(get("/api/me"), token))
            .andExpect(jsonPath("$.syncStatus").value("FAILED"))
            .andExpect(jsonPath("$.syncError").value("LeetCode: That user does not exist."));
    }

    @Test
    void rejectsInvalidLeetCodeHandles() throws Exception {
        String token = newUser("badhandle");
        mvc.perform(jsonBody(auth(put("/api/me/leetcode"), token), Map.of("username", "has spaces!")))
            .andExpect(status().isBadRequest());
    }
}
