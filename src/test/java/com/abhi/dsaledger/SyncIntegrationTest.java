package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.jobs.Job;
import com.abhi.dsaledger.sync.LeetCodeClient;
import com.abhi.dsaledger.sync.LeetCodeClient.AcceptedSubmission;
import com.abhi.dsaledger.sync.LeetCodeClient.LeetCodeException;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * The LeetCode client is replaced by a mock: the job queue, circuit breaker, sync logic and SQL run for real,
 * the network does not.
 */
class SyncIntegrationTest extends IntegrationTestBase {

    @MockitoBean
    LeetCodeClient leetCode;

    private long queueSync(String token) throws Exception {
        return body(mvc.perform(auth(post("/api/me/sync"), token)).andExpect(status().isAccepted())
            .andExpect(jsonPath("$.status").value("QUEUED"))).get("jobId").asLong();
    }

    @Test
    void syncRunsAsAJobAndRecordsCatalogMatchesOnceWithTheEarliestAcceptance() throws Exception {
        String token = newUser("sync");
        mvc.perform(auth(post("/api/me/sync"), token)).andExpect(status().isBadRequest());

        mvc.perform(jsonBody(auth(put("/api/me/leetcode"), token), Map.of("username", "lc_handle")))
            .andExpect(status().isOk()).andExpect(jsonPath("$.leetcodeUsername").value("lc_handle"));

        Instant first = Instant.parse("2026-11-01T10:00:00Z");
        Instant later = Instant.parse("2026-11-05T10:00:00Z");
        when(leetCode.recentAccepted(eq("lc_handle"), anyInt())).thenReturn(List.of(
            new AcceptedSubmission("two-sum", "Two Sum", later),
            new AcceptedSubmission("two-sum", "Two Sum", first),
            new AcceptedSubmission("edit-distance", "Edit Distance", later),
            new AcceptedSubmission("not-in-our-catalog", "Something Else", later)));

        long jobId = queueSync(token);
        // Clicking again while it is queued returns the same job rather than queuing a second one.
        assertThat(queueSync(token)).isEqualTo(jobId);
        mvc.perform(auth(get("/api/me"), token)).andExpect(jsonPath("$.syncStatus").value("QUEUED"));

        Job job = awaitJob(jobId);
        assertThat(job.status()).isEqualTo("DONE");
        assertThat(job.result().get("fetched").asInt()).isEqualTo(3);
        assertThat(job.result().get("matched").asInt()).isEqualTo(2);
        assertThat(job.result().get("newlySolved").asInt()).isEqualTo(2);
        verify(leetCode, times(1)).recentAccepted(eq("lc_handle"), anyInt());

        // The owner can read the job; another user cannot even see that it exists.
        mvc.perform(auth(get("/api/jobs/" + jobId), token)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("DONE")).andExpect(jsonPath("$.type").value("leetcode-sync"));
        mvc.perform(auth(get("/api/jobs/" + jobId), newUser("nosy"))).andExpect(status().isNotFound());
        mvc.perform(auth(get("/api/jobs/" + jobId), adminToken())).andExpect(status().isOk());

        mvc.perform(auth(get("/api/me/solved"), token))
            .andExpect(jsonPath("$.length()").value(2))
            .andExpect(jsonPath("$[?(@.slug=='two-sum')].solvedAt").value("2026-11-01T10:00:00Z"))
            .andExpect(jsonPath("$[0].source").value("LEETCODE"));

        // A second sync with the same data changes nothing.
        assertThat(awaitJob(queueSync(token)).result().get("newlySolved").asInt()).isZero();
        mvc.perform(auth(get("/api/me"), token))
            .andExpect(jsonPath("$.syncStatus").value("OK"))
            .andExpect(jsonPath("$.lastSyncedAt").exists())
            .andExpect(jsonPath("$.solved").value(2));
    }

    @Test
    void unknownUserFailsAtOnceWithoutRetries() throws Exception {
        String token = newUser("syncfail");
        mvc.perform(jsonBody(auth(put("/api/me/leetcode"), token), Map.of("username", "ghost_user")))
            .andExpect(status().isOk());
        when(leetCode.recentAccepted(eq("ghost_user"), anyInt()))
            .thenThrow(new LeetCodeException("LeetCode: That user does not exist.", false));

        Job job = awaitJob(queueSync(token));
        assertThat(job.status()).isEqualTo("DEAD");
        assertThat(job.attempts()).isEqualTo(1);
        assertThat(job.lastError()).isEqualTo("LeetCode: That user does not exist.");
        mvc.perform(auth(get("/api/me"), token))
            .andExpect(jsonPath("$.syncStatus").value("FAILED"))
            .andExpect(jsonPath("$.syncError").value("LeetCode: That user does not exist."));
    }

    @Test
    void temporaryFailureIsRetriedWithBackoffAndThenSucceeds() throws Exception {
        String token = newUser("flaky");
        mvc.perform(jsonBody(auth(put("/api/me/leetcode"), token), Map.of("username", "flaky_net")))
            .andExpect(status().isOk());
        when(leetCode.recentAccepted(eq("flaky_net"), anyInt()))
            .thenThrow(new LeetCodeException("LeetCode request failed: 502 Bad Gateway", true))
            .thenReturn(List.of(new AcceptedSubmission("climbing-stairs", "Climbing Stairs", Instant.now())));

        Job job = awaitJob(queueSync(token));
        assertThat(job.status()).isEqualTo("DONE");
        assertThat(job.attempts()).isEqualTo(2);
        assertThat(job.result().get("newlySolved").asInt()).isEqualTo(1);
        mvc.perform(auth(get("/api/me"), token)).andExpect(jsonPath("$.syncStatus").value("OK"))
            .andExpect(jsonPath("$.syncError").doesNotExist());
    }

    @Test
    void rejectsInvalidLeetCodeHandles() throws Exception {
        String token = newUser("badhandle");
        mvc.perform(jsonBody(auth(put("/api/me/leetcode"), token), Map.of("username", "has spaces!")))
            .andExpect(status().isBadRequest());
    }
}
