package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

class ApiFlowIntegrationTest extends IntegrationTestBase {

    @Test
    void registerLoginAndRejectBadCredentials() throws Exception {
        String token = newUser("alice");
        String name = usernameOf(token);
        mvc.perform(auth(get("/api/me"), token)).andExpect(status().isOk())
            .andExpect(jsonPath("$.username").value(name))
            .andExpect(jsonPath("$.role").value("USER"))
            .andExpect(jsonPath("$.solved").value(0));

        mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", name, "password", "quiet-river-stone-42")))
            .andExpect(status().isConflict());
        mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", name, "password", "wrong-password")))
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.detail").value("invalid username or password"));
        mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", "x", "password", "short")))
            .andExpect(status().isBadRequest());
        mvc.perform(get("/api/me")).andExpect(status().isUnauthorized());
        mvc.perform(auth(get("/api/me"), token + "tampered")).andExpect(status().isUnauthorized());
    }

    @Test
    void catalogIsPublicAndFilters() throws Exception {
        // Counted, not hard-coded: other test classes import problems into the shared database.
        int hard = jdbcForJobs.queryForObject("SELECT count(*) FROM problem WHERE difficulty = 'HARD'", Integer.class);
        int graph = jdbcForJobs.queryForObject("SELECT count(*) FROM problem_topic WHERE topic = 'graph'",
            Integer.class);
        assertThat(hard).isGreaterThanOrEqualTo(10);
        mvc.perform(get("/api/problems").param("difficulty", "HARD").param("size", "100"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.total").value(hard))
            .andExpect(jsonPath("$.items[*].difficulty", everyItem(org.hamcrest.Matchers.is("HARD"))))
            .andExpect(jsonPath("$.items[0].solved").doesNotExist());

        mvc.perform(get("/api/problems").param("topic", "Binary-Search").param("q", "rotated"))
            .andExpect(jsonPath("$.total").value(2));

        mvc.perform(get("/api/problems/two-sum")).andExpect(status().isOk())
            .andExpect(jsonPath("$.topics", hasItem("hash-table")));
        mvc.perform(get("/api/problems/nope")).andExpect(status().isNotFound())
            .andExpect(jsonPath("$.requestId").exists());
        mvc.perform(get("/api/topics")).andExpect(jsonPath("$[?(@.topic=='graph')].problems").value(graph));
        mvc.perform(get("/api/problems").param("size", "500")).andExpect(status().isBadRequest());
    }

    @Test
    void markingSolvedIsIdempotentAndMovesTheLeaderboard() throws Exception {
        String bob = newUser("bob");
        String carol = newUser("carol");

        mvc.perform(auth(post("/api/me/solved/median-of-two-sorted-arrays"), bob)).andExpect(status().isCreated());
        mvc.perform(auth(post("/api/me/solved/median-of-two-sorted-arrays"), bob)).andExpect(status().isOk());
        mvc.perform(auth(post("/api/me/solved/two-sum"), bob)).andExpect(status().isCreated());
        mvc.perform(auth(post("/api/me/solved/does-not-exist"), bob)).andExpect(status().isNotFound());
        mvc.perform(auth(post("/api/me/solved/3sum"), carol)).andExpect(status().isCreated());

        mvc.perform(auth(get("/api/problems").param("q", "two sum"), bob))
            .andExpect(jsonPath("$.items[0].solved").value(true));

        JsonNode board = body(mvc.perform(get("/api/leaderboard").param("limit", "200"))).get("entries");
        JsonNode bobRow = row(board, usernameOf(bob));
        JsonNode carolRow = row(board, usernameOf(carol));
        assertThat(bobRow.get("score").asInt()).isEqualTo(5 + 1);
        assertThat(bobRow.get("hard").asInt()).isEqualTo(1);
        assertThat(carolRow.get("score").asInt()).isEqualTo(3);
        assertThat(bobRow.get("rank").asInt()).isLessThan(carolRow.get("rank").asInt());

        // Unmarking updates the score row and the Redis index straight away.
        mvc.perform(auth(delete("/api/me/solved/median-of-two-sorted-arrays"), bob)).andExpect(status().isNoContent());
        board = body(mvc.perform(get("/api/leaderboard").param("limit", "200"))).get("entries");
        assertThat(row(board, usernameOf(bob)).get("score").asInt()).isEqualTo(1);

        mvc.perform(auth(get("/api/me/solved"), bob)).andExpect(jsonPath("$[0].slug").value("two-sum"))
            .andExpect(jsonPath("$[0].source").value("MANUAL"));
    }

    @Test
    void cohortsHaveTheirOwnLeaderboardForMembersOnly() throws Exception {
        String owner = newUser("owner");
        String friend = newUser("friend");
        String outsider = newUser("outsider");

        JsonNode cohort = body(mvc.perform(jsonBody(auth(post("/api/cohorts"), owner), Map.of("name", "Fall batch")))
            .andExpect(status().isCreated()));
        long id = cohort.get("id").asLong();
        String code = cohort.get("joinCode").asText();
        assertThat(code).matches("[A-HJ-NP-Z2-9]{8}");

        mvc.perform(jsonBody(auth(post("/api/cohorts/join"), friend), Map.of("code", code.toLowerCase())))
            .andExpect(status().isOk()).andExpect(jsonPath("$.members").value(2))
            .andExpect(jsonPath("$.owner").value(false));
        mvc.perform(jsonBody(auth(post("/api/cohorts/join"), friend), Map.of("code", "NOSUCHCD")))
            .andExpect(status().isNotFound());

        mvc.perform(auth(post("/api/me/solved/trapping-rain-water"), friend)).andExpect(status().isCreated());
        mvc.perform(auth(post("/api/me/solved/two-sum"), outsider)).andExpect(status().isCreated());

        JsonNode board = body(mvc.perform(auth(get("/api/cohorts/" + id + "/leaderboard"), owner))
            .andExpect(status().isOk()));
        assertThat(board).hasSize(1); // the owner has no solves yet; the outsider is not a member
        assertThat(board.get(0).get("username").asText()).isEqualTo(usernameOf(friend));

        mvc.perform(auth(get("/api/cohorts/" + id + "/leaderboard"), outsider)).andExpect(status().isNotFound());
        mvc.perform(auth(get("/api/cohorts"), friend)).andExpect(jsonPath("$[0].name").value("Fall batch"));

        mvc.perform(auth(delete("/api/cohorts/" + id + "/members/me"), friend)).andExpect(status().isNoContent());
        mvc.perform(auth(get("/api/cohorts/" + id + "/leaderboard"), friend)).andExpect(status().isNotFound());
    }

    @Test
    void adminImportUpsertsAndIsAdminOnly() throws Exception {
        String user = newUser("eve");
        List<Map<String, Object>> batch = List.of(
            Map.of("slug", "jump-game", "title", "Jump Game", "difficulty", "MEDIUM", "topics", List.of("Greedy")),
            Map.of("slug", "two-sum", "title", "Two Sum", "difficulty", "EASY",
                "topics", List.of("array", "hash-table")));

        mvc.perform(jsonBody(auth(post("/api/admin/problems/import"), user), batch)).andExpect(status().isForbidden());

        String admin = adminToken();
        mvc.perform(jsonBody(auth(post("/api/admin/problems/import"), admin), batch)).andExpect(status().isOk())
            .andExpect(jsonPath("$.created").value(1)).andExpect(jsonPath("$.updated").value(1));
        mvc.perform(get("/api/problems/jump-game")).andExpect(jsonPath("$.topics[0]").value("greedy"));

        mvc.perform(jsonBody(auth(post("/api/admin/problems/import"), admin),
                List.of(Map.of("slug", "Bad Slug", "title", "x", "difficulty", "EASY", "topics", List.of("a")))))
            .andExpect(status().isBadRequest());

        mvc.perform(auth(delete("/api/admin/problems/jump-game"), admin)).andExpect(status().isNoContent());
        mvc.perform(get("/api/problems/jump-game")).andExpect(status().isNotFound());
    }

    @Test
    void insightsReflectSolves() throws Exception {
        String token = newUser("ivy");
        for (String slug : List.of("binary-search", "first-bad-version", "koko-eating-bananas")) {
            mvc.perform(auth(post("/api/me/solved/" + slug), token)).andExpect(status().isCreated());
        }
        mvc.perform(auth(get("/api/me/insights").param("narrative", "true"), token))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.report.solved").value(3))
            .andExpect(jsonPath("$.report.score").value(1 + 1 + 3))
            .andExpect(jsonPath("$.report.streaks.current").value(1))
            .andExpect(jsonPath("$.report.weakestTopics.length()").value(3))
            .andExpect(jsonPath("$.report.nextProblems.length()").value(5))
            // No LLM in tests, so no narrative even when asked.
            .andExpect(jsonPath("$.narrative").doesNotExist());
    }

    @Test
    void opsEndpointsAndRequestIds() throws Exception {
        mvc.perform(get("/actuator/health/readiness")).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("UP"));
        mvc.perform(get("/api/topics").header("X-Request-Id", "trace-123"))
            .andExpect(header().string("X-Request-Id", "trace-123"));
        mvc.perform(get("/api/topics").header("X-Request-Id", "bad id with spaces"))
            .andExpect(header().string("X-Request-Id", org.hamcrest.Matchers.not("bad id with spaces")));
        mvc.perform(get("/actuator/prometheus")).andExpect(status().isOk())
            .andExpect(content().string(containsString("http_server_requests_seconds")));
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
            .andExpect(content().string(containsString("/api/lectures/ask")));
    }

    private static JsonNode row(JsonNode board, String username) {
        for (JsonNode r : board) {
            if (r.get("username").asText().equals(username)) {
                return r;
            }
        }
        throw new AssertionError(username + " not on the leaderboard");
    }
}
