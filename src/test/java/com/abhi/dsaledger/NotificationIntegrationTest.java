package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.abhi.dsaledger.jobs.Job;
import com.abhi.dsaledger.notify.NotificationScheduler;
import com.abhi.dsaledger.notify.NotificationType;
import com.abhi.dsaledger.notify.Notifications;
import com.abhi.dsaledger.notify.SecurityAlerts;
import com.abhi.dsaledger.sync.LeetCodeSyncService;
import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

class NotificationIntegrationTest extends IntegrationTestBase {

    @Autowired
    NotificationScheduler scheduler;

    @Autowired
    Notifications notifications;

    @Autowired
    SecurityAlerts alerts;

    @Autowired
    LeetCodeSyncService sync;

    /** A registered user with a verified address. */
    private record Learner(String token, String username, long id, String email) {
    }

    private Learner learner(String prefix) throws Exception {
        String token = newUser(prefix);
        String username = usernameOf(token);
        String email = username + "@example.test";
        jdbcForJobs.update("UPDATE app_user SET email = ?, email_verified_at = now() WHERE username = ?", email, username);
        long id = jdbcForJobs.queryForObject("SELECT id FROM app_user WHERE username = ?", Long.class, username);
        return new Learner(token, username, id, email);
    }

    private void optIn(Learner l, String timeZone, NotificationType... types) throws Exception {
        Map<String, Boolean> enabled = new java.util.HashMap<>();
        for (NotificationType t : types) {
            enabled.put(t.name(), true);
        }
        mvc.perform(jsonBody(auth(put("/api/me/notification-settings"), l.token()),
                Map.of("timeZone", timeZone, "enabled", enabled)))
            .andExpect(status().isOk());
    }

    private void solve(Learner l, Instant at) {
        Long problem = jdbcForJobs.queryForObject("""
            SELECT id FROM problem p WHERE NOT EXISTS
              (SELECT 1 FROM solved_problem s WHERE s.user_id = ? AND s.problem_id = p.id) ORDER BY id LIMIT 1
            """, Long.class, l.id());
        jdbcForJobs.update("INSERT INTO solved_problem (user_id, problem_id, solved_at, source) VALUES (?, ?, ?, 'MANUAL')",
            l.id(), problem, Timestamp.from(at));
    }

    private List<Map<String, Object>> rows(Learner l, NotificationType type) {
        return jdbcForJobs.queryForList("SELECT * FROM notification WHERE user_id = ? AND type = ? AND channel = 'EMAIL' ORDER BY id",
            l.id(), type.name());
    }

    private List<Mail> mail(Learner l, String subjectPart) {
        return mailTo(l.email()).stream().filter(m -> m.subject().contains(subjectPart)).toList();
    }

    @Test
    void settingsListEveryKindAndRefuseInvalidChanges() throws Exception {
        Learner l = learner("notify-settings");
        JsonNode s = body(mvc.perform(auth(get("/api/me/notification-settings"), l.token())).andExpect(status().isOk()));
        assertThat(s.get("timeZone").asString()).isEqualTo("UTC");
        assertThat(s.get("emailVerified").asBoolean()).isTrue();
        assertThat(s.get("kinds")).hasSize(NotificationType.values().length);
        JsonNode reset = find(s.get("kinds"), "PASSWORD_RESET");
        assertThat(reset.get("required").asBoolean()).isTrue();
        assertThat(find(s.get("kinds"), "STREAK_REMINDER").get("enabled").asBoolean()).isFalse(); // opt-in

        mvc.perform(jsonBody(auth(put("/api/me/notification-settings"), l.token()),
                Map.of("enabled", Map.of("PASSWORD_RESET", false))))
            .andExpect(status().isBadRequest());
        // New-sign-in alerts are required: switching them off is what someone with a stolen password would do.
        mvc.perform(jsonBody(auth(put("/api/me/notification-settings"), l.token()),
                Map.of("enabled", Map.of("NEW_SIGN_IN", false))))
            .andExpect(status().isBadRequest());
        mvc.perform(jsonBody(auth(put("/api/me/notification-settings"), l.token()),
                Map.of("enabled", Map.of("NO_SUCH_KIND", true))))
            .andExpect(status().isBadRequest());
        mvc.perform(jsonBody(auth(put("/api/me/notification-settings"), l.token()), Map.of("timeZone", "Mars/Olympus")))
            .andExpect(status().isBadRequest());
        mvc.perform(jsonBody(auth(put("/api/me/notification-settings"), l.token()), Map.of("timeZone", "+05:30")))
            .andExpect(status().isBadRequest()); // offsets ignore daylight saving: region names only

        JsonNode updated = body(mvc.perform(jsonBody(auth(put("/api/me/notification-settings"), l.token()),
                Map.of("timeZone", "Asia/Kolkata", "enabled", Map.of("WEEKLY_DIGEST", true, "SYNC_FAILED", false))))
            .andExpect(status().isOk()));
        assertThat(updated.get("timeZone").asString()).isEqualTo("Asia/Kolkata");
        assertThat(find(updated.get("kinds"), "WEEKLY_DIGEST").get("enabled").asBoolean()).isTrue();
        assertThat(find(updated.get("kinds"), "SYNC_FAILED").get("enabled").asBoolean()).isFalse();

        mvc.perform(get("/api/me/notification-settings")).andExpect(status().isUnauthorized());
    }

    @Test
    void streakReminderGoesOutAtTheLearnersEveningOncePerDayAndOnlyWhileTheStreakIsAtRisk() throws Exception {
        Learner l = learner("notify-streak");
        ZoneId zone = ZoneId.of("Asia/Kolkata");
        optIn(l, zone.getId(), NotificationType.STREAK_REMINDER);
        // A fixed day, so the test never straddles midnight in Kolkata (18:30 UTC).
        LocalDate today = LocalDate.of(2026, 11, 18);
        solve(l, today.minusDays(1).atTime(12, 0).atZone(zone).toInstant());
        Instant evening = today.atTime(20, 30).atZone(zone).toInstant();
        CLOCK.pin(evening);

        scheduler.runAt(today.atTime(15, 30).atZone(zone).toInstant()); // not the reminder hour yet
        assertThat(rows(l, NotificationType.STREAK_REMINDER)).isEmpty();

        scheduler.runAt(evening);
        scheduler.runAt(evening.plusSeconds(600)); // a second run in the same hour adds nothing
        assertThat(rows(l, NotificationType.STREAK_REMINDER)).hasSize(1);
        sendQueuedEmails();
        List<Mail> sent = mail(l, "streak");
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).subject()).isEqualTo("Keep your 1-day streak going");
        assertThat(sent.get(0).body()).contains("before midnight (Asia/Kolkata)").contains("/#unsubscribe=");
        assertThat(sent.get(0).headers()).containsEntry("List-Unsubscribe-Post", "List-Unsubscribe=One-Click");

        // Solving today before the reminder goes out: it is skipped when sent.
        jdbcForJobs.update("DELETE FROM notification WHERE user_id = ? AND type = 'STREAK_REMINDER'", l.id());
        solve(l, today.atTime(19, 0).atZone(zone).toInstant());
        scheduler.runAt(evening);
        sendQueuedEmails();
        assertThat(rows(l, NotificationType.STREAK_REMINDER)).singleElement()
            .satisfies(r -> {
                assertThat(r.get("status")).isEqualTo("SKIPPED");
                assertThat(r.get("reason")).isEqualTo("already solved today");
            });
        assertThat(mail(l, "streak")).hasSize(1);
    }

    @Test
    void weeklyDigestSummarisesTheWeekAndItsUnsubscribeLinkTurnsItOff() throws Exception {
        Learner l = learner("notify-digest");
        optIn(l, "UTC", NotificationType.WEEKLY_DIGEST);
        LocalDate monday = LocalDate.of(2026, 11, 23);
        Instant digestTime = monday.atTime(LocalTime.of(8, 15)).toInstant(ZoneOffset.UTC);
        CLOCK.pin(digestTime);
        solve(l, digestTime.minusSeconds(86400));
        solve(l, digestTime.minusSeconds(2 * 86400));
        solve(l, digestTime.minusSeconds(3600)); // today: counted in next week's digest, not this one

        scheduler.runAt(digestTime);
        scheduler.runAt(digestTime);
        assertThat(rows(l, NotificationType.WEEKLY_DIGEST)).hasSize(1);
        sendQueuedEmails();
        Mail digest = mail(l, "Your DSA Ledger week").get(0);
        assertThat(digest.subject()).isEqualTo("Your DSA Ledger week: 2 solves");
        assertThat(digest.body()).contains("Solved this week: 2").contains("Solved in total:  3 of ")
            .contains("Worth trying next:");

        String header = digest.headers().get("List-Unsubscribe");
        String token = header.substring(header.indexOf("token=") + 6, header.length() - 1);
        assertThat(token).startsWith("v2." + l.id() + ".WEEKLY_DIGEST.");
        // A forged secret, or a kind that is always sent, does nothing.
        String forged = token.substring(0, token.length() - 4) + "0000";
        mvc.perform(post("/api/notifications/unsubscribe").param("token", forged)).andExpect(status().isBadRequest());
        mvc.perform(post("/api/notifications/unsubscribe")
                .param("token", token.replace("WEEKLY_DIGEST", "PASSWORD_RESET")))
            .andExpect(status().isBadRequest());
        // One click from a mail client: signed out, form body as RFC 8058 sends it.
        mvc.perform(post("/api/notifications/unsubscribe").param("token", token)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED).content("List-Unsubscribe=One-Click"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.type").value("WEEKLY_DIGEST"));

        scheduler.runAt(digestTime.plusSeconds(7 * 86400));
        assertThat(rows(l, NotificationType.WEEKLY_DIGEST)).hasSize(1);
    }

    @Test
    void signInFromANewBrowserAlertsTheOwnerButTheFirstAndRepeatedOnesDoNot() throws Exception {
        Learner l = learner("notify-signin");
        login(l, "Firefox on Linux");
        login(l, "Firefox on Linux");
        assertThat(rows(l, NotificationType.NEW_SIGN_IN)).isEmpty();
        login(l, "Safari on iPhone");
        login(l, "Safari on iPhone");
        assertThat(rows(l, NotificationType.NEW_SIGN_IN)).hasSize(1);
        sendQueuedEmails();
        Mail m = mail(l, "New sign-in").get(0);
        assertThat(m.body()).contains("Browser: Safari on iPhone").contains("Address: 127.0.0.1");
    }

    @Test
    void securityAlertsAreAlwaysSentAndCannotBeUnsubscribed() throws Exception {
        Learner l = learner("notify-security");
        alerts.lockedOut(l.username(), 30);
        alerts.lockedOut(l.username(), 60); // the same hour: one email
        alerts.sessionReused(l.id(), UUID.randomUUID(), 3);
        sendQueuedEmails();
        Mail locked = mail(l, "was locked").get(0);
        assertThat(mail(l, "was locked")).hasSize(1);
        assertThat(locked.body()).contains("locked for 30 seconds").doesNotContain("#unsubscribe=");
        assertThat(locked.headers()).doesNotContainKey("List-Unsubscribe");
        assertThat(mail(l, "stolen")).hasSize(1);
    }

    @Test
    void changingTheEmailTellsTheOldVerifiedAddress() throws Exception {
        Learner l = learner("notify-email");
        String newAddress = "new-" + l.email();
        mvc.perform(jsonBody(auth(put("/api/me/email"), l.token()),
                Map.of("email", newAddress, "currentPassword", "quiet-river-stone-42")))
            .andExpect(status().isAccepted());
        sendQueuedEmails();
        Mail notice = mail(l, "email address of your DSA Ledger account was changed").get(0);
        assertThat(notice.body()).contains("changed to n***@example.test");
        assertThat(mailTo(newAddress)).anyMatch(m -> m.subject().startsWith("Confirm your email"));
    }

    @Test
    void aKindTurnedOffBeforeSendingIsSkippedAndAnUnverifiedAddressGetsNothing() throws Exception {
        Learner l = learner("notify-skip");
        sync.markFailed(l.id(), "LeetCode said no");
        sync.markFailed(l.id(), "again, the same day"); // one failure email a day
        assertThat(rows(l, NotificationType.SYNC_FAILED)).hasSize(1);
        mvc.perform(jsonBody(auth(put("/api/me/notification-settings"), l.token()),
                Map.of("enabled", Map.of("SYNC_FAILED", false))))
            .andExpect(status().isOk());
        sendQueuedEmails();
        assertThat(rows(l, NotificationType.SYNC_FAILED).get(0)).containsEntry("status", "SKIPPED")
            .containsEntry("reason", "turned off");
        // Turned off: not even recorded any more.
        notifications.queue(l.id(), NotificationType.SYNC_FAILED, Map.of(), Notifications.Key.none());
        assertThat(rows(l, NotificationType.SYNC_FAILED)).hasSize(1);

        Learner unverified = learner("notify-unverified");
        jdbcForJobs.update("UPDATE app_user SET email_verified_at = NULL WHERE id = ?", unverified.id());
        notifications.queue(unverified.id(), NotificationType.PASSWORD_CHANGED, Map.of(), Notifications.Key.none());
        sendQueuedEmails();
        assertThat(rows(unverified, NotificationType.PASSWORD_CHANGED).get(0))
            .containsEntry("status", "SKIPPED").containsEntry("reason", "address not verified");
        assertThat(mailTo(unverified.email())).isEmpty();

        JsonNode log = body(mvc.perform(auth(get("/api/me/notifications"), l.token())).andExpect(status().isOk()));
        assertThat(log.get(0).get("type").asString()).isEqualTo("SYNC_FAILED");
        assertThat(log.get(0).get("status").asString()).isEqualTo("SKIPPED");
    }

    @Test
    void aFailingMailServerIsRetriedThenTheNotificationIsMarkedFailed() throws Exception {
        Learner l = learner("notify-fail");
        long id = notifications.queue(l.id(), NotificationType.PASSWORD_CHANGED, Map.of(), Notifications.Key.none())
            .orElseThrow();
        long jobId = jdbcForJobs.queryForObject("SELECT id FROM job WHERE dedupe_key = ?", Long.class,
            "notification:" + id);
        FAIL_MAIL = true;
        Job job;
        try {
            job = awaitJob(jobId);
        } finally {
            FAIL_MAIL = false;
        }
        assertThat(job.status()).isEqualTo("DEAD");
        assertThat(job.attempts()).isEqualTo(5);
        Map<String, Object> row = jdbcForJobs.queryForMap("SELECT status, reason FROM notification WHERE id = ?", id);
        assertThat(row.get("status")).isEqualTo("FAILED");
        assertThat((String) row.get("reason")).contains("mail server unavailable");

        String admin = adminToken();
        mvc.perform(auth(get("/api/admin/notifications").param("status", "FAILED").param("userId",
                String.valueOf(l.id())), admin))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$[0].id").value(id));
        mvc.perform(auth(get("/api/admin/notifications"), l.token())).andExpect(status().isForbidden());
    }

    @Test
    void theStaffMemberWhoAddedALectureIsToldWhenItIsReady() throws Exception {
        String admin = adminToken();
        String adminEmail = "admin-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
        jdbcForJobs.update("UPDATE app_user SET email = ?, email_verified_at = now() WHERE username = ?", adminEmail,
            ADMIN);
        try {
            JsonNode r = body(mvc.perform(jsonBody(auth(post("/api/admin/lectures"), admin), Map.of(
                    "title", "Notification test lecture", "topics", List.of("array"),
                    "transcript", "Arrays keep items next to each other in memory, so reading any index is fast.")))
                .andExpect(status().isAccepted()));
            long lectureId = r.get("lectureId").asLong();
            assertThat(awaitJob(r.get("jobId").asLong()).status()).isEqualTo("DONE");
            sendQueuedEmails();
            assertThat(mailTo(adminEmail)).anyMatch(m -> m.subject().equals("Lecture ready: Notification test lecture")
                && m.body().contains("(id " + lectureId + ")"));
            jdbcForJobs.update("DELETE FROM lecture WHERE id = ?", lectureId);
        } finally {
            jdbcForJobs.update("UPDATE app_user SET email = NULL, email_verified_at = NULL WHERE username = ?", ADMIN);
        }
    }

    private void login(Learner l, String userAgent) throws Exception {
        mvc.perform(post("/api/auth/login").header("User-Agent", userAgent).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username", l.username(), "password", "quiet-river-stone-42"))))
            .andExpect(status().isOk());
    }

    private static JsonNode find(JsonNode kinds, String type) {
        for (JsonNode k : kinds) {
            if (k.get("type").asString().equals(type)) {
                return k;
            }
        }
        throw new AssertionError("no kind " + type);
    }
}
