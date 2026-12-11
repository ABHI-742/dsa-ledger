package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

/** Query parameter limits, inputs cleaned before validation, and the database's own limits. */
class RequestValidationIntegrationTest extends IntegrationTestBase {

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    TransactionTemplate tx;

    /** Every bad parameter gets the same 400 as a bad body: title "Validation failed" and an errors list. */
    private void assertFieldError(ResultActions result, String field) throws Exception {
        JsonNode bad = body(result.andExpect(status().isBadRequest()));
        assertThat(bad.get("title").asText()).isEqualTo("Validation failed");
        assertThat(bad.get("errors").toString()).contains("\"field\":\"" + field + "\"");
    }

    @Test
    void outOfRangeQueryParametersGetFieldErrors() throws Exception {
        assertFieldError(mvc.perform(get("/api/leaderboard").param("limit", "0")), "limit");
        assertFieldError(mvc.perform(get("/api/problems").param("size", "101")), "size");
        assertFieldError(mvc.perform(get("/api/problems").param("page", "-1")), "page");
        assertFieldError(mvc.perform(get("/api/problems").param("q", "x".repeat(101))), "q");
        assertFieldError(mvc.perform(get("/api/problems").param("topic", "x".repeat(41))), "topic");

        String admin = adminToken();
        assertFieldError(mvc.perform(auth(get("/api/admin/jobs"), admin).param("limit", "500")), "limit");
        assertFieldError(mvc.perform(auth(get("/api/admin/jobs"), admin).param("status", "nope")), "status");
        mvc.perform(auth(get("/api/admin/jobs"), admin).param("status", "dead")).andExpect(status().isOk());
        assertFieldError(mvc.perform(auth(get("/api/admin/security-events"), admin).param("limit", "0")), "limit");
    }

    @Test
    void aQuestionAboutANegativeLectureIdIsRefused() throws Exception {
        assertFieldError(mvc.perform(jsonBody(auth(post("/api/lectures/ask"), newUser("ask")),
            Map.of("question", "what is a heap?", "lectureId", -1))), "lectureId");
    }

    @Test
    void registrationTrimsTheEmailAndTreatsABlankOneAsNone() throws Exception {
        String blank = "v" + UUID.randomUUID().toString().substring(0, 8);
        mvc.perform(jsonBody(post("/api/auth/register"),
            Map.of("username", blank, "password", "quiet-river-stone-42", "email", "   ")))
            .andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("SELECT email FROM app_user WHERE username = ?", String.class, blank)).isNull();

        String padded = "v" + UUID.randomUUID().toString().substring(0, 8);
        mvc.perform(jsonBody(post("/api/auth/register"),
            Map.of("username", padded, "password", "quiet-river-stone-42", "email", "  " + padded + "@example.com ")))
            .andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("SELECT email FROM app_user WHERE username = ?", String.class, padded))
            .isEqualTo(padded + "@example.com");
    }

    @Test
    void importedProblemTitlesAreTrimmed() throws Exception {
        String slug = "trim-" + UUID.randomUUID().toString().substring(0, 8);
        mvc.perform(jsonBody(auth(post("/api/admin/problems/import"), adminToken()), List.of(Map.of(
                "slug", slug, "title", "  Two Sum  ", "difficulty", "EASY", "topics", List.of("array")))))
            .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT title FROM problem WHERE slug = ?", String.class, slug))
            .isEqualTo("Two Sum");

        assertFieldError(mvc.perform(jsonBody(auth(post("/api/admin/problems/import"), adminToken()), List.of(Map.of(
            "slug", slug, "title", "   ", "difficulty", "EASY", "topics", List.of("array"))))), "[0].title");
    }

    @Test
    void pooledConnectionsCarryAStatementTimeout() {
        assertThat(jdbc.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("30s");
        // A statement over the limit is cancelled by Postgres and surfaces as QueryTimeoutException (answered 503).
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            jdbc.execute("SET LOCAL statement_timeout = '50ms'");
            jdbc.queryForObject("SELECT pg_sleep(1)::text", String.class);
        })).isInstanceOf(QueryTimeoutException.class);
    }
}
