package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.notify.NotificationScheduler;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Spaced repetition (attempts, cards, notes) and cohort assignments with deadlines. */
class ReviewsAndAssignmentsIntegrationTest extends IntegrationTestBase {

    @Autowired
    NotificationScheduler scheduler;

    private long idOf(String token) {
        return jdbcForJobs.queryForObject("SELECT id FROM app_user WHERE username = ?", Long.class,
            usernameOf(token));
    }

    private JsonNode attempt(String token, String slug, String outcome, int rating) throws Exception {
        return body(mvc.perform(jsonBody(auth(post("/api/me/attempts"), token),
            Map.of("slug", slug, "outcome", outcome, "minutes", 20, "rating", rating))).andExpect(status().isCreated()));
    }

    @Test
    void aSolveSchedulesAReviewAndRatingsMoveIt() throws Exception {
        String token = newUser("review");
        LocalDate today = LocalDate.now(ZoneOffset.UTC);

        // A first solved attempt is a solve (it scores) and creates a card due tomorrow; it is not a review.
        JsonNode first = attempt(token, "two-sum", "SOLVED", 3);
        assertThat(first.get("attempt").get("review").asBoolean()).isFalse();
        assertThat(first.get("nextDue").asString()).isEqualTo(today.plusDays(1).toString());
        assertThat(body(mvc.perform(auth(get("/api/me/solved"), token)))).hasSize(1);
        // Solving through the old endpoint creates a card too (the database trigger).
        mvc.perform(auth(post("/api/me/solved/valid-parentheses"), token)).andExpect(status().isCreated());
        assertThat(body(mvc.perform(auth(get("/api/me/reviews"), token)))).isEmpty();

        // Two days later both are due, oldest first.
        CLOCK.pin(Instant.now().plus(Duration.ofDays(2)));
        JsonNode due = body(mvc.perform(auth(get("/api/me/reviews"), token)));
        assertThat(due.findValuesAsString("slug")).containsExactlyInAnyOrder("two-sum", "valid-parentheses");

        JsonNode good = attempt(token, "two-sum", "SOLVED", 3);
        assertThat(good.get("attempt").get("review").asBoolean()).isTrue();
        assertThat(good.get("intervalDays").asInt()).isEqualTo(1);
        JsonNode forgot = attempt(token, "valid-parentheses", "FAILED", 4); // failing counts as "again"
        assertThat(forgot.get("attempt").get("rating").asInt()).isEqualTo(1);
        assertThat(body(mvc.perform(auth(get("/api/me/reviews"), token)))).isEmpty();

        JsonNode summary = body(mvc.perform(auth(get("/api/me/reviews/summary"), token)));
        assertThat(summary.get("cards").asInt()).isEqualTo(2);
        assertThat(summary.get("retentionByTopic")).isNotEmpty();
        assertThat(summary.get("retentionByTopic").get(0).get("retained").asDouble()).isZero(); // the lapse first

        JsonNode history = body(mvc.perform(auth(get("/api/me/attempts").param("slug", "two-sum"), token)));
        assertThat(history).hasSize(2);
        mvc.perform(jsonBody(auth(post("/api/me/attempts"), token),
            Map.of("slug", "two-sum", "outcome", "SOLVED", "rating", 5))).andExpect(status().isBadRequest());
        mvc.perform(jsonBody(auth(post("/api/me/attempts"), token),
            Map.of("slug", "no-such-problem", "outcome", "SOLVED", "rating", 3))).andExpect(status().isNotFound());
    }

    @Test
    void notesArePrivateToTheirAuthor() throws Exception {
        String token = newUser("notes");
        String other = newUser("notes-other");
        mvc.perform(jsonBody(auth(put("/api/me/notes/two-sum"), token), Map.of("note", "hash map of complements")))
            .andExpect(status().isNoContent());
        assertThat(body(mvc.perform(auth(get("/api/me/notes/two-sum"), token))).get("note").asString())
            .isEqualTo("hash map of complements");
        assertThat(body(mvc.perform(auth(get("/api/me/notes/two-sum"), other))).get("note").asString()).isEmpty();
        mvc.perform(auth(delete("/api/me/notes/two-sum"), token)).andExpect(status().isNoContent());
        assertThat(body(mvc.perform(auth(get("/api/me/notes/two-sum"), token))).get("note").asString()).isEmpty();
    }

    @Test
    void cohortAssignmentsTrackSolvesAndWarnBeforeTheDeadline() throws Exception {
        String owner = newUser("as-owner");
        String member = newUser("as-member");
        String stranger = newUser("as-stranger");
        JsonNode cohort = body(mvc.perform(jsonBody(auth(post("/api/cohorts"), owner), Map.of("name", "Sliding window"))));
        long id = cohort.get("id").asLong();
        mvc.perform(jsonBody(auth(post("/api/cohorts/join"), member), Map.of("code", cohort.get("joinCode").asString())))
            .andExpect(status().isOk());
        mvc.perform(auth(post("/api/me/solved/two-sum"), member)).andExpect(status().isCreated());

        Instant dueAt = Instant.now().plus(Duration.ofHours(20));
        Map<String, Object> body = Map.of("title", "Week 1", "dueAt", dueAt.toString(),
            "problems", List.of("two-sum", "valid-parentheses"));
        mvc.perform(jsonBody(auth(post("/api/cohorts/" + id + "/assignments"), member), body))
            .andExpect(status().isNotFound()); // members cannot set work
        JsonNode created = body(mvc.perform(jsonBody(auth(post("/api/cohorts/" + id + "/assignments"), owner), body))
            .andExpect(status().isCreated()));
        long aid = created.get("id").asLong();
        mvc.perform(jsonBody(auth(post("/api/cohorts/" + id + "/assignments"), owner),
            Map.of("title", "Bad", "dueAt", dueAt.toString(), "problems", List.of("no-such-problem"))))
            .andExpect(status().isBadRequest());

        // The member was told, and their earlier solve already counts.
        assertThat(body(mvc.perform(auth(get("/api/me/inbox"), member))).findValuesAsString("type"))
            .contains("ASSIGNMENT_CREATED");
        JsonNode mine = body(mvc.perform(auth(get("/api/cohorts/" + id + "/assignments"), member))).get(0);
        assertThat(mine.get("solved").asInt()).isEqualTo(1);
        assertThat(mine.get("done").asBoolean()).isFalse();
        mvc.perform(auth(get("/api/cohorts/" + id + "/assignments"), stranger)).andExpect(status().isNotFound());
        mvc.perform(auth(get("/api/cohorts/" + id + "/assignments/" + aid + "/progress"), member))
            .andExpect(status().isNotFound());

        // Due within a day: the member with work left is told once; the owner (nothing solved) too.
        scheduler.runAt(Instant.now());
        scheduler.runAt(Instant.now());
        assertThat(jdbcForJobs.queryForObject("SELECT count(*) FROM notification WHERE user_id = ? "
            + "AND type = 'ASSIGNMENT_DUE_SOON' AND channel = 'IN_APP'", Integer.class, idOf(member))).isEqualTo(1);

        mvc.perform(auth(post("/api/me/solved/valid-parentheses"), member)).andExpect(status().isCreated());
        JsonNode progress = body(mvc.perform(auth(get("/api/cohorts/" + id + "/assignments/" + aid + "/progress"), owner)));
        assertThat(progress.get(0).get("username").asString()).isEqualTo(usernameOf(member));
        assertThat(progress.get(0).get("done").asBoolean()).isTrue();

        mvc.perform(auth(delete("/api/cohorts/" + id + "/assignments/" + aid), owner)).andExpect(status().isNoContent());
        assertThat(body(mvc.perform(auth(get("/api/cohorts/" + id + "/assignments"), member)))).isEmpty();
    }
}
