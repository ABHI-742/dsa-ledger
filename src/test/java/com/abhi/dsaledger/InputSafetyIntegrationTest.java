package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;

/** Links that end up in an href, and the request body size limit. */
class InputSafetyIntegrationTest extends IntegrationTestBase {

    @Autowired
    JdbcTemplate jdbc;

    private static String slug() {
        return "safe-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static Map<String, Object> problem(String slug, String url) {
        return Map.of("slug", slug, "title", "A problem", "difficulty", "EASY", "url", url, "topics", List.of("array"));
    }

    @Test
    void aProblemImportRefusesScriptLinks() throws Exception {
        String admin = adminToken();
        JsonNode bad = body(mvc.perform(jsonBody(auth(post("/api/admin/problems/import"), admin),
                List.of(problem(slug(), "javascript:alert(document.cookie)"))))
            .andExpect(status().isBadRequest()));
        assertThat(bad.get("title").asText()).isEqualTo("Validation failed");
        assertThat(bad.get("errors").toString()).contains("\"field\":\"[0].url\"").contains("must be an http or https URL");

        String ok = slug();
        mvc.perform(jsonBody(auth(post("/api/admin/problems/import"), admin),
                List.of(problem(ok, "https://leetcode.com/problems/two-sum/"))))
            .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT url FROM problem WHERE slug = ?", String.class, ok))
            .isEqualTo("https://leetcode.com/problems/two-sum/");
    }

    @Test
    void aProblemImportRefusesANullEntry() throws Exception {
        String body = "[" + json.writeValueAsString(problem(slug(), "https://leetcode.com/problems/two-sum/")) + ",null]";
        JsonNode bad = body(mvc.perform(auth(post("/api/admin/problems/import"), adminToken())
                .contentType(MediaType.APPLICATION_JSON).content(body))
            .andExpect(status().isBadRequest()));
        assertThat(bad.get("errors").toString()).contains("\"field\":\"[1]\"").contains("must not be null");
    }

    @Test
    void aLectureRefusesScriptLinks() throws Exception {
        mvc.perform(jsonBody(auth(post("/api/admin/lectures"), adminToken()), Map.of(
                "title", "Sneaky", "videoUrl", "data:text/html,<script>alert(1)</script>",
                "topics", List.of("graph"), "transcript", "Some words about graphs.")))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.errors[0].field").value("videoUrl"));
    }

    @Test
    void theDatabaseRefusesNonHttpLinksToo() {
        assertThatThrownBy(() -> jdbc.update(
            "INSERT INTO problem (slug, title, difficulty, url) VALUES (?, 'x', 'EASY', 'javascript:alert(1)')", slug()))
            .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(
            "INSERT INTO lecture (title, video_url) VALUES ('x', 'vbscript:msgbox(1)')"))
            .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void anOversizedBodyIsRefusedBeforeItIsParsed() throws Exception {
        String token = newUser("big");
        String huge = "{\"name\":\"" + "a".repeat(1_100_000) + "\"}"; // over the 1 MB default
        mvc.perform(auth(post("/api/cohorts"), token).contentType(MediaType.APPLICATION_JSON).content(huge))
            .andExpect(status().isPayloadTooLarge())
            .andExpect(jsonPath("$.status").value(413))
            .andExpect(jsonPath("$.requestId").isNotEmpty());
    }

    @Test
    void adminEndpointsTakeLargerBodiesUpToTheirOwnLimit() throws Exception {
        String admin = adminToken();
        // 1.5 MB: past the general limit, within the admin one, so it reaches validation (title too long).
        String mid = json.writeValueAsString(List.of(Map.of("slug", slug(), "title", "t".repeat(1_500_000),
            "difficulty", "EASY", "topics", List.of("array"))));
        mvc.perform(auth(post("/api/admin/problems/import"), admin).contentType(MediaType.APPLICATION_JSON).content(mid))
            .andExpect(status().isBadRequest());
        String over = "[{\"title\":\"" + "t".repeat(8_500_000) + "\"}]"; // over the 8 MB admin limit
        mvc.perform(auth(post("/api/admin/problems/import"), admin).contentType(MediaType.APPLICATION_JSON).content(over))
            .andExpect(status().isPayloadTooLarge());
    }
}
