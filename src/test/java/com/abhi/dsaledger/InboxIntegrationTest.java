package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;

import com.abhi.dsaledger.notify.NotificationType;
import com.abhi.dsaledger.notify.Notifications;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The in-app inbox: which notices land there, reading them, and paging. */
class InboxIntegrationTest extends IntegrationTestBase {

    @Autowired
    Notifications notifications;

    private long idOf(String token) {
        return jdbcForJobs.queryForObject("SELECT id FROM app_user WHERE username = ?", Long.class,
            usernameOf(token));
    }

    @Test
    void securityAndActivityNoticesLandInTheInboxAccountLinksDoNot() throws Exception {
        String token = newUser("inbox");
        long id = idOf(token);
        notifications.queue(id, NotificationType.SYNC_FAILED, Map.of("leetcodeUsername", "someone",
            "error", "LeetCode request failed: HTTP 502"), Notifications.Key.once("inbox-test-sync:" + id));
        // The same dedupe key again: no second email and no second inbox item.
        notifications.queue(id, NotificationType.SYNC_FAILED, Map.of(), Notifications.Key.once("inbox-test-sync:" + id));
        notifications.queue(id, NotificationType.PASSWORD_RESET, Map.of()); // a link to click: email only
        notifications.queue(id, NotificationType.SESSION_REUSED, Map.of("revokedTokens", 2));

        JsonNode inbox = body(mvc.perform(auth(get("/api/me/inbox"), token)).andExpect(status().isOk()));
        assertThat(inbox.findValuesAsString("type")).containsExactly("SESSION_REUSED", "SYNC_FAILED");
        assertThat(inbox.get(1).get("title").asString()).isEqualTo("LeetCode sync failed");
        assertThat(inbox.get(1).get("body").asString()).contains("someone").contains("HTTP 502");
        assertThat(inbox.get(1).get("readAt").isNull()).isTrue();
        assertThat(body(mvc.perform(auth(get("/api/me/inbox/unread-count"), token))).get("unread").asInt())
            .isEqualTo(2);

        // Read one; another user cannot read (or learn about) it.
        long first = inbox.get(1).get("id").asLong();
        String other = newUser("inbox-other");
        mvc.perform(auth(post("/api/me/inbox/" + first + "/read"), other)).andExpect(status().isNotFound());
        mvc.perform(auth(post("/api/me/inbox/" + first + "/read"), token)).andExpect(status().isNoContent());
        JsonNode unread = body(mvc.perform(auth(get("/api/me/inbox").param("unread", "true"), token)));
        assertThat(unread.findValuesAsString("type")).containsExactly("SESSION_REUSED");

        // Paging backwards from the newest.
        JsonNode older = body(mvc.perform(auth(get("/api/me/inbox").param("before",
            inbox.get(0).get("id").asString()), token)));
        assertThat(older.findValuesAsString("type")).containsExactly("SYNC_FAILED");

        assertThat(body(mvc.perform(auth(post("/api/me/inbox/read-all"), token))).get("marked").asInt())
            .isEqualTo(1);
        assertThat(body(mvc.perform(auth(get("/api/me/inbox/unread-count"), token))).get("unread").asInt())
            .isZero();

        // The email delivery log lists only email: the two queued emails, not the inbox copies.
        JsonNode log = body(mvc.perform(auth(get("/api/me/notifications"), token)));
        assertThat(log.findValuesAsString("type")).containsExactlyInAnyOrder("SESSION_REUSED", "SYNC_FAILED",
            "PASSWORD_RESET");
        mvc.perform(get("/api/me/inbox")).andExpect(status().isUnauthorized());
    }
}
