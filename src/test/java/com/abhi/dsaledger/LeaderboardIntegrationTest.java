package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;

import com.abhi.dsaledger.leaderboard.LeaderboardReconciler;
import com.abhi.dsaledger.leaderboard.LeaderboardService;
import tools.jackson.databind.JsonNode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

class LeaderboardIntegrationTest extends IntegrationTestBase {

    @Autowired
    LeaderboardService leaderboard;

    @Autowired
    LeaderboardReconciler reconciler;

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    JdbcTemplate jdbc;

    private LeaderboardService postgresOnly() {
        StringRedisTemplate broken = mock(StringRedisTemplate.class);
        when(broken.opsForZSet()).thenThrow(new RedisConnectionFailureException("down"));
        return new LeaderboardService(org.springframework.jdbc.core.simple.JdbcClient.create(jdbc), broken, new SimpleMeterRegistry());
    }

    private void solve(String token, String... slugs) throws Exception {
        for (String s : slugs) {
            mvc.perform(auth(post("/api/me/solved/" + s), token)).andExpect(status().isCreated());
        }
    }

    @Test
    void redisAndPostgresAgreeOnOrderAndRanks() throws Exception {
        solve(newUser("lb-a"), "edit-distance", "n-queens");            // 10
        solve(newUser("lb-b"), "two-sum", "3sum", "subsets");           // 7
        solve(newUser("lb-c"), "binary-search", "permutations", "lru-cache"); // 7

        LeaderboardService.Board fromRedis = leaderboard.global(200);
        LeaderboardService.Board fromPostgres = postgresOnly().global(200);
        assertThat(fromRedis.source()).isEqualTo("redis");
        assertThat(fromPostgres.source()).isEqualTo("postgres");
        assertThat(fromRedis.entries()).extracting(LeaderboardService.Entry::score)
            .isEqualTo(fromPostgres.entries().stream().map(LeaderboardService.Entry::score).toList());
        assertThat(fromRedis.entries()).extracting(LeaderboardService.Entry::rank)
            .isEqualTo(fromPostgres.entries().stream().map(LeaderboardService.Entry::rank).toList());
        // Scores are non-increasing and equal scores share a rank.
        List<LeaderboardService.Entry> e = fromRedis.entries();
        for (int i = 1; i < e.size(); i++) {
            assertThat(e.get(i).score()).isLessThanOrEqualTo(e.get(i - 1).score());
            if (e.get(i).score() == e.get(i - 1).score()) {
                assertThat(e.get(i).rank()).isEqualTo(e.get(i - 1).rank());
            }
        }
    }

    @Test
    void myRankCountsOnlyUsersWithMorePoints() throws Exception {
        String first = newUser("rank-1");
        String second = newUser("rank-2");
        String noSolves = newUser("rank-0");
        solve(first, "median-of-two-sorted-arrays", "trapping-rain-water", "merge-k-sorted-lists",
            "minimum-window-substring", "word-ladder", "serialize-and-deserialize-binary-tree",
            "find-median-from-data-stream", "largest-rectangle-in-histogram", "n-queens", "edit-distance"); // 50
        solve(second, "median-of-two-sorted-arrays", "trapping-rain-water", "merge-k-sorted-lists",
            "minimum-window-substring", "word-ladder", "serialize-and-deserialize-binary-tree",
            "find-median-from-data-stream", "largest-rectangle-in-histogram", "n-queens", "edit-distance"); // 50

        JsonNode a = body(mvc.perform(auth(get("/api/leaderboard/me"), first)).andExpect(status().isOk()));
        JsonNode b = body(mvc.perform(auth(get("/api/leaderboard/me"), second)));
        assertThat(a.get("source").asString()).isEqualTo("redis");
        assertThat(a.get("score").asInt()).isEqualTo(50);
        assertThat(a.get("rank").asInt()).isEqualTo(b.get("rank").asInt()); // tie shares the rank
        assertThat(a.get("rank").asInt()).isEqualTo(1 + jdbc.queryForObject(
            "SELECT count(*) FROM user_score WHERE score > 50", Integer.class));

        mvc.perform(auth(get("/api/leaderboard/me"), noSolves))
            .andExpect(jsonPath("$.rank").doesNotExist()).andExpect(jsonPath("$.score").value(0));

        long userId = Long.parseLong(new String(java.util.Base64.getUrlDecoder()
            .decode(first.split("\\.")[1])).replaceAll(".*\"sub\":\"(\\d+)\".*", "$1"));
        assertThat(postgresOnly().myRank(userId).rank()).isEqualTo(a.get("rank").asInt());
    }

    @Test
    void reconcileRestoresAWipedIndexAndBoardSurvivesRedisOutage() throws Exception {
        solve(newUser("lb-wipe"), "coin-change");
        long rows = jdbc.queryForObject("SELECT count(*) FROM user_score", Long.class);

        redis.delete("dsaledger:lb:global");
        // Index lost, Postgres untouched: the board is served from Postgres until the index is rebuilt.
        LeaderboardService.Board meanwhile = leaderboard.global(200);
        assertThat(meanwhile.source()).isEqualTo("postgres");
        assertThat(meanwhile.entries()).hasSize((int) Math.min(rows, 200));
        reconciler.reconcile();
        assertThat(redis.opsForZSet().zCard("dsaledger:lb:global")).isEqualTo(rows);
        assertThat(leaderboard.global(200).entries()).hasSize((int) Math.min(rows, 200));

        assertThat(postgresOnly().global(5).entries()).hasSize((int) Math.min(rows, 5));
    }
}
