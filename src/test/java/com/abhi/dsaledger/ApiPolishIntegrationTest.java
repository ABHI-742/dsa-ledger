package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;

import com.abhi.dsaledger.jobs.Job;
import com.abhi.dsaledger.mail.AccountEmailJob;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MvcResult;

/** The P2 API fixes: cohort lifecycle, paging, conditional GETs, Location headers, error bodies. */
class ApiPolishIntegrationTest extends IntegrationTestBase {

    @Autowired
    AccountEmailJob accountEmailJob;

    @Test
    void cohortLifecycleLeaveRulesAndOwnerDelete() throws Exception {
        String owner = newUser("co-owner");
        String member = newUser("co-member");
        String stranger = newUser("co-stranger");
        JsonNode cohort = body(mvc.perform(jsonBody(auth(post("/api/cohorts"), owner), Map.of("name", "Graphs club")))
            .andExpect(status().isCreated()));
        long id = cohort.get("id").asLong();
        mvc.perform(jsonBody(auth(post("/api/cohorts/join"), member), Map.of("code", cohort.get("joinCode").asText())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.members").value(2));

        // Not a member: 404, as on the cohort's leaderboard, rather than a silent 204.
        mvc.perform(auth(delete("/api/cohorts/" + id + "/members/me"), stranger)).andExpect(status().isNotFound());
        // The owner cannot walk away from members; only delete.
        mvc.perform(auth(delete("/api/cohorts/" + id + "/members/me"), owner)).andExpect(status().isConflict());
        mvc.perform(auth(delete("/api/cohorts/" + id), member)).andExpect(status().isNotFound());

        mvc.perform(auth(delete("/api/cohorts/" + id + "/members/me"), member)).andExpect(status().isNoContent());
        // The last member leaving removes the cohort.
        mvc.perform(auth(delete("/api/cohorts/" + id + "/members/me"), owner)).andExpect(status().isNoContent());
        assertThat(jdbcForJobs.queryForObject("SELECT count(*) FROM cohort WHERE id = ?", Integer.class, id)).isZero();

        long second = body(mvc.perform(jsonBody(auth(post("/api/cohorts"), owner), Map.of("name", "Trees club"))))
            .get("id").asLong();
        mvc.perform(auth(delete("/api/cohorts/" + second), owner)).andExpect(status().isNoContent());
        mvc.perform(auth(get("/api/cohorts"), owner)).andExpect(jsonPath("$.length()").value(0));
    }

    @Test
    void publicReadsAnswerConditionalGetsAndVaryOnAuthorization() throws Exception {
        MvcResult first = mvc.perform(get("/api/problems/two-sum")).andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "private, no-cache"))
            .andExpect(header().stringValues(HttpHeaders.VARY, org.hamcrest.Matchers.hasItem("Authorization")))
            .andExpect(jsonPath("$.solved").doesNotExist())
            .andReturn();
        String etag = first.getResponse().getHeader(HttpHeaders.ETAG);
        assertThat(etag).isNotBlank();
        mvc.perform(get("/api/problems/two-sum").header(HttpHeaders.IF_NONE_MATCH, etag))
            .andExpect(status().isNotModified());

        // Signed in, the single problem says whether the caller solved it.
        String token = newUser("etag");
        mvc.perform(auth(get("/api/problems/two-sum"), token)).andExpect(jsonPath("$.solved").value(false));
        mvc.perform(auth(post("/api/me/solved/two-sum"), token)).andExpect(status().isCreated());
        mvc.perform(auth(get("/api/problems/two-sum"), token)).andExpect(jsonPath("$.solved").value(true));
    }

    @Test
    void acceptedJobsPointAtTheirStatusAndReplaysRepeatTheHeader() throws Exception {
        String token = newUser("loc");
        jdbcForJobs.update("UPDATE app_user SET leetcode_username = ? WHERE username = ?", "someone",
            usernameOf(token));
        MvcResult accepted = mvc.perform(auth(post("/api/me/sync"), token).header("Idempotency-Key", "sync-1"))
            .andExpect(status().isAccepted()).andReturn();
        long jobId = json.readTree(accepted.getResponse().getContentAsString()).get("jobId").asLong();
        try {
            assertThat(accepted.getResponse().getHeader(HttpHeaders.LOCATION)).isEqualTo("/api/jobs/" + jobId);
            mvc.perform(auth(post("/api/me/sync"), token).header("Idempotency-Key", "sync-1"))
                .andExpect(status().isAccepted())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(header().string(HttpHeaders.LOCATION, "/api/jobs/" + jobId));
        } finally {
            jdbcForJobs.update("DELETE FROM job WHERE id = ?", jobId);
        }
    }

    @Test
    void logsPageBackwardsWithABeforeCursor() throws Exception {
        String token = newUser("page");
        String name = usernameOf(token);
        for (int i = 0; i < 3; i++) {
            jdbcForJobs.update("""
                INSERT INTO security_event (type, user_id, username, details)
                SELECT 'LOGIN_FAILED', id, username, '{}'::jsonb FROM app_user WHERE username = ?
                """, name);
        }
        JsonNode page1 = body(mvc.perform(auth(get("/api/me/security-events").param("limit", "2"), token)));
        assertThat(page1).hasSize(2);
        long last = page1.get(1).get("id").asLong();
        JsonNode page2 = body(mvc.perform(auth(get("/api/me/security-events").param("limit", "2")
            .param("before", String.valueOf(last)), token)));
        assertThat(page2).isNotEmpty();
        page2.forEach(e -> assertThat(e.get("id").asLong()).isLessThan(last));
    }

    @Test
    void unknownJobRetryIs404AndABadLegacyEmailJobFailsOnce() throws Exception {
        mvc.perform(auth(post("/api/admin/jobs/987654321/retry"), adminToken())).andExpect(status().isNotFound());
        assertThatThrownBy(() -> accountEmailJob.handle(json.readTree("{\"userId\":1,\"kind\":\"NOPE\"}"), null))
            .isInstanceOf(Job.PermanentFailure.class);
    }

    @Test
    void firewallRejectionsAreProblemJson() throws Exception {
        // The MockMvc chain includes Spring Security's FilterChainProxy, and with it the firewall.
        mvc.perform(get("/api/problems/%2e%2e/topics"))
            .andExpect(status().isBadRequest())
            .andExpect(header().string(HttpHeaders.CONTENT_TYPE,
                org.hamcrest.Matchers.startsWith("application/problem+json")))
            .andExpect(jsonPath("$.requestId").exists());
    }
}
