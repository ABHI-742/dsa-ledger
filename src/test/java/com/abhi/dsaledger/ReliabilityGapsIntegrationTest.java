package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.UUID;

import com.abhi.dsaledger.jobs.Job;
import com.abhi.dsaledger.notify.NotificationScheduler;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** The P1 reliability and abuse findings of docs/gap-analysis.md, each shown fixed. */
class ReliabilityGapsIntegrationTest extends IntegrationTestBase {

    private static final String PW = "quiet-river-stone-42";

    @Autowired
    NotificationScheduler scheduler;

    @Test
    void aRunningJobKeepsItsLeaseWhileItsWorkerIsAlive() {
        long id = jobQueue.enqueue("heartbeat-test", Map.of(), null, "heartbeat:" + UUID.randomUUID(), 3);
        String worker = "test-worker-" + UUID.randomUUID();
        // Claim it with a one-second lease, as a worker would; wait past it with heartbeats in between.
        assertThat(jdbcForJobs.update("""
            UPDATE job SET status = 'RUNNING', locked_by = ?, locked_until = now() + interval '1 second',
                           attempts = attempts + 1 WHERE id = ?
            """, worker, id)).isEqualTo(1);
        assertThat(jobQueue.extendLeases(worker, Duration.ofMinutes(5))).isEqualTo(1);
        jdbcForJobs.update("UPDATE job SET updated_at = now() WHERE id = ?", id);
        jobQueue.reapExpiredLeases();
        assertThat(jobQueue.find(id).orElseThrow().status()).isEqualTo("RUNNING");

        // At shutdown the worker hands it back at once, without spending the attempt.
        assertThat(jobQueue.release(worker)).isEqualTo(1);
        Job released = jobQueue.find(id).orElseThrow();
        assertThat(released.status()).isEqualTo("QUEUED");
        assertThat(released.attempts()).isZero();
        jdbcForJobs.update("DELETE FROM job WHERE id = ?", id); // no handler for it in this context
    }

    @Test
    void liveJobCountsCountOnlyWhatIsWorthWatching() {
        Map<String, Long> counts = jobQueue.liveCounts();
        assertThat(counts).containsOnlyKeys("QUEUED", "RUNNING", "DEAD");
    }

    @Test
    void aReminderMissedDuringADeployIsCaughtUpOnceLaterThatEvening() throws Exception {
        String token = verifiedUser("catch-up");
        mvc.perform(auth(jsonBody(put("/api/me/notification-settings"),
                Map.of("timeZone", "Asia/Kolkata", "enabled", Map.of("STREAK_REMINDER", true))), token))
            .andExpect(status().isOk());
        long id = userId(token);
        // Yesterday's solve: a streak to keep, nothing solved today.
        ZoneId zone = ZoneId.of("Asia/Kolkata");
        LocalDate day = LocalDate.of(2026, 12, 2);
        jdbcForJobs.update("""
            INSERT INTO solved_problem (user_id, problem_id, solved_at, source)
            SELECT ?, id, ?, 'MANUAL' FROM problem ORDER BY id LIMIT 1
            """, id, java.sql.Timestamp.from(day.minusDays(1).atTime(12, 0).atZone(zone).toInstant()));
        Instant missed = day.atTime(20, 0).atZone(zone).toInstant();
        Instant later = day.atTime(21, 0).atZone(zone).toInstant();
        // The 20:00 run never happened; the 21:00 one sends it, and a 22:00 one does not send it again.
        scheduler.runAt(later);
        scheduler.runAt(later.plusSeconds(3600));
        assertThat(jdbcForJobs.queryForObject("SELECT count(*) FROM notification WHERE user_id = ? "
            + "AND type = 'STREAK_REMINDER'", Integer.class, id)).isEqualTo(1);
    }

    @Test
    void aNotificationWhoseJobWasLostIsMarkedFailedAndNoLongerBlocksItsKey() {
        long user = jdbcForJobs.queryForObject("SELECT id FROM app_user ORDER BY id LIMIT 1", Long.class);
        Long stranded = jdbcForJobs.queryForObject("""
            INSERT INTO notification (user_id, type, params, dedupe_key, created_at)
            VALUES (?, 'SYNC_FAILED', '{}'::jsonb, ?, now() - interval '2 days') RETURNING id
            """, Long.class, user, "stranded:" + UUID.randomUUID());
        scheduler.purgeOld();
        assertThat(jdbcForJobs.queryForObject("SELECT status FROM notification WHERE id = ?", String.class, stranded))
            .isEqualTo("FAILED");
    }

    @Test
    void emailChangesAreLimitedSoAnAccountCannotFloodAnInbox() throws Exception {
        String token = newUser("flood");
        for (int i = 0; i < 3; i++) {
            mvc.perform(auth(jsonBody(put("/api/me/email"),
                    Map.of("email", "flood-" + UUID.randomUUID() + "@example.test", "currentPassword", PW)), token))
                .andExpect(status().isAccepted());
        }
        mvc.perform(auth(jsonBody(put("/api/me/email"),
                Map.of("email", "flood-" + UUID.randomUUID() + "@example.test", "currentPassword", PW)), token))
            .andExpect(status().isTooManyRequests());
    }

    @Test
    void oneAddressGetsAtMostThreeVerificationLinksADayFromAnyNumberOfAccounts() throws Exception {
        String victim = "victim-" + UUID.randomUUID() + "@example.test";
        for (int i = 0; i < 4; i++) {
            String name = "bomb" + i + "-" + UUID.randomUUID().toString().substring(0, 6);
            mvc.perform(jsonBody(post("/api/auth/register"),
                Map.of("username", name, "password", PW, "email", victim))).andExpect(status().isCreated());
        }
        sendQueuedEmails();
        assertThat(mailTo(victim)).hasSize(3);
    }

    private String verifiedUser(String prefix) throws Exception {
        String name = prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
        String email = name + "@example.test";
        JsonNode s = body(mvc.perform(jsonBody(post("/api/auth/register"),
            Map.of("username", name, "password", PW, "email", email))).andExpect(status().isCreated()));
        jdbcForJobs.update("UPDATE app_user SET email_verified_at = now() WHERE lower(username) = lower(?)", name);
        return s.get("token").asText();
    }

    private static long userId(String token) {
        String payload = new String(java.util.Base64.getUrlDecoder().decode(token.split("\\.")[1]));
        return Long.parseLong(payload.replaceAll(".*\"sub\":\"(\\d+)\".*", "$1"));
    }
}
