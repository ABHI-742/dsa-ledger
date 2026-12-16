package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.abhi.dsaledger.notify.NotificationPreferences;
import com.abhi.dsaledger.notify.NotificationTemplates;
import com.abhi.dsaledger.notify.NotificationType;
import com.abhi.dsaledger.user.AppUserRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;

/** The P0 findings of docs/gap-analysis.md, each shown fixed. */
class SecurityGapsIntegrationTest extends IntegrationTestBase {

    private static final String PW = "quiet-river-stone-42";
    private static final String NEW_PW = "copper-harbor-willow-3";

    @Autowired
    StringRedisTemplate redis;

    @Autowired
    NotificationTemplates templates;

    @Autowired
    AppUserRepository users;

    private static long idOf(String token) {
        String payload = new String(java.util.Base64.getUrlDecoder().decode(token.split("\\.")[1]));
        return Long.parseLong(payload.replaceAll(".*\"sub\":\"(\\d+)\".*", "$1"));
    }

    @Test
    void aRoleWrittenIntoRedisByHandGrantsNothing() throws Exception {
        String token = newUser("redis-forge");
        long id = idOf(token);
        mvc.perform(auth(get("/api/me"), token)).andExpect(status().isOk()); // caches the real state, signed
        String key = "dsaledger:user-state:" + id;
        assertThat(redis.opsForValue().get(key)).matches("\\d+:USER:[A-Za-z0-9_-]{43}");

        // Anyone who can reach Redis tries to promote the account, with and without a made-up MAC.
        for (String forged : List.of("99:ADMIN", "99:ADMIN:" + "A".repeat(43))) {
            redis.opsForValue().set(key, forged);
            mvc.perform(auth(get("/api/admin/security-events"), token)).andExpect(status().isForbidden());
            assertThat(redis.opsForValue().get(key)).matches("\\d+:USER:[A-Za-z0-9_-]{43}");
        }
    }

    @Test
    void concurrentSolvesForOneUserNeverLosePoints() throws Exception {
        String token = newUser("race");
        long id = idOf(token);
        JsonNode catalog = body(mvc.perform(get("/api/problems").param("size", "40")).andExpect(status().isOk()));
        List<String> slugs = new ArrayList<>();
        catalog.get("items").forEach(p -> slugs.add(p.get("slug").asString()));
        assertThat(slugs).hasSizeGreaterThanOrEqualTo(20);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round + 1 < 20; round += 2) {
                CountDownLatch go = new CountDownLatch(1);
                List<Future<Integer>> results = new ArrayList<>();
                for (String slug : List.of(slugs.get(round), slugs.get(round + 1))) {
                    results.add(pool.submit(() -> {
                        go.await();
                        return mvc.perform(auth(post("/api/me/solved/" + slug), token)).andReturn().getResponse()
                            .getStatus();
                    }));
                }
                go.countDown();
                for (Future<Integer> r : results) {
                    assertThat(r.get()).isIn(200, 201);
                }
                Integer stored = jdbcForJobs.queryForObject("SELECT score FROM user_score WHERE user_id = ?",
                    Integer.class, id);
                Integer actual = jdbcForJobs.queryForObject("""
                    SELECT sum(CASE p.difficulty WHEN 'EASY' THEN 1 WHEN 'MEDIUM' THEN 3 ELSE 5 END)::int
                    FROM solved_problem s JOIN problem p ON p.id = s.problem_id WHERE s.user_id = ?
                    """, Integer.class, id);
                assertThat(stored).as("score after round %d", round / 2).isEqualTo(actual);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void responsesWithTokensAreNeverStoredForIdempotentReplay() throws Exception {
        String token = newUser("idem-secret");
        long id = idOf(token);
        String key = "pw-" + UUID.randomUUID();
        mvc.perform(auth(jsonBody(post("/api/me/password"), Map.of("currentPassword", "quiet-river-stone-42",
                "newPassword", NEW_PW)), token).header("Idempotency-Key", key))
            .andExpect(status().isOk());
        assertThat(jdbcForJobs.queryForObject("SELECT count(*) FROM idempotency_key WHERE user_id = ?", Integer.class,
            id)).isZero();
    }

    @Test
    void aKeyWhoseFirstRequestDiedIsTakenOverAfterTwoMinutes() throws Exception {
        String token = newUser("idem-stale");
        long id = idOf(token);
        String key = "cohort-" + UUID.randomUUID();
        Map<String, String> cohort = Map.of("name", "Stale key club");
        mvc.perform(auth(jsonBody(post("/api/cohorts"), cohort), token).header("Idempotency-Key", key))
            .andExpect(status().isCreated());
        // As if the replica died mid-request: the row is still "in progress".
        jdbcForJobs.update("UPDATE idempotency_key SET status = NULL, body = NULL WHERE user_id = ? AND idem_key = ?",
            id, key);
        mvc.perform(auth(jsonBody(post("/api/cohorts"), cohort), token).header("Idempotency-Key", key))
            .andExpect(status().isConflict()); // could still be running
        jdbcForJobs.update("UPDATE idempotency_key SET created_at = now() - interval '3 minutes' "
            + "WHERE user_id = ? AND idem_key = ?", id, key);
        mvc.perform(auth(jsonBody(post("/api/cohorts"), cohort), token).header("Idempotency-Key", key))
            .andExpect(status().isCreated());
        // A different body under that key is still refused, abandoned or not.
        mvc.perform(auth(jsonBody(post("/api/cohorts"), Map.of("name", "Other")), token).header("Idempotency-Key", key))
            .andExpect(status().isUnprocessableEntity());
    }

    @Test
    void unsubscribeLinksExpireAndDieWithAPasswordChange() throws Exception {
        String token = newUser("unsub-life");
        long id = idOf(token);
        NotificationPreferences inThePast = new NotificationPreferences(org.springframework.jdbc.core.simple.JdbcClient.create(jdbcForJobs),
            Clock.offset(Clock.systemUTC(), Duration.ofDays(-61)));
        String expired = inThePast.unsubscribeToken(id, NotificationType.WEEKLY_DIGEST).orElseThrow();
        mvc.perform(post("/api/notifications/unsubscribe").param("token", expired)).andExpect(status().isBadRequest());

        NotificationPreferences now = new NotificationPreferences(org.springframework.jdbc.core.simple.JdbcClient.create(jdbcForJobs), Clock.systemUTC());
        String fresh = now.unsubscribeToken(id, NotificationType.WEEKLY_DIGEST).orElseThrow();
        assertThat(now.unsubscribeToken(id, NotificationType.NEW_SIGN_IN)).isEmpty(); // required: no link at all
        // The token travels in the body, as the web page sends it.
        mvc.perform(post("/api/notifications/unsubscribe").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .content("token=" + fresh))
            .andExpect(status().isOk());

        String beforeChange = now.unsubscribeToken(id, NotificationType.SYNC_FAILED).orElseThrow();
        mvc.perform(auth(jsonBody(post("/api/me/password"), Map.of("currentPassword", "quiet-river-stone-42",
                "newPassword", NEW_PW)), token))
            .andExpect(status().isOk());
        mvc.perform(post("/api/notifications/unsubscribe").param("token", beforeChange))
            .andExpect(status().isBadRequest());
    }

    @Test
    void reRenderingTheSameResetEmailKeepsItsLinkWorking() throws Exception {
        String user = "rerender-" + UUID.randomUUID().toString().substring(0, 8);
        verifiedAccount(user, user + "@example.test");
        var account = users.findByUsernameIgnoreCase(user).orElseThrow();
        var empty = JsonNodeFactory.instance.objectNode();
        String first = link(((NotificationTemplates.Message) templates.render(NotificationType.PASSWORD_RESET, account,
            empty, 987_654_321L)).body(), "reset-password");
        String second = link(((NotificationTemplates.Message) templates.render(NotificationType.PASSWORD_RESET, account,
            empty, 987_654_321L)).body(), "reset-password");
        assertThat(second).isEqualTo(first);
        mvc.perform(jsonBody(post("/api/auth/password-reset/confirm"), Map.of("token", first, "newPassword", NEW_PW)))
            .andExpect(status().isNoContent());
    }

    @Test
    void theOwnerCanUndoAnEmailChangeAndLockTheIntruderOut() throws Exception {
        String user = "takeover-" + UUID.randomUUID().toString().substring(0, 8);
        String owner = user + "@owner.example.test";
        String intruder = user + "@intruder.example.test";
        String session = verifiedAccount(user, owner);

        // The intruder knows the password: changes the address, confirms it, then changes the password.
        mvc.perform(auth(jsonBody(put("/api/me/email"), Map.of("email", intruder, "currentPassword", PW)), session))
            .andExpect(status().isAccepted());
        sendQueuedEmails();
        mvc.perform(jsonBody(post("/api/auth/email/verify"), Map.of("token", lastLink(intruder, "verify-email"))))
            .andExpect(status().isNoContent());
        JsonNode changed = body(mvc.perform(auth(jsonBody(post("/api/me/password"),
            Map.of("currentPassword", PW, "newPassword", NEW_PW)), session)).andExpect(status().isOk()));
        String intruderSession = changed.get("token").asString();
        sendQueuedEmails();
        // The owner hears about the password change at the address they still read.
        assertThat(mailTo(owner)).anyMatch(m -> m.subject().equals("Your DSA Ledger password was changed"));

        mvc.perform(jsonBody(post("/api/auth/email/revert"), Map.of("token", lastLink(owner, "revert-email"))))
            .andExpect(status().isNoContent());
        // The intruder is out: their session ends and the password they set no longer works.
        mvc.perform(auth(get("/api/me"), intruderSession)).andExpect(status().isUnauthorized());
        mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", user, "password", NEW_PW)))
            .andExpect(status().isUnauthorized());
        // The link works once.
        mvc.perform(jsonBody(post("/api/auth/email/revert"), Map.of("token", lastLink(owner, "revert-email"))))
            .andExpect(status().isBadRequest());

        sendQueuedEmails();
        mvc.perform(jsonBody(post("/api/auth/password-reset/confirm"),
                Map.of("token", lastLink(owner, "reset-password"), "newPassword", "maple-lantern-orbit-58")))
            .andExpect(status().isNoContent());
        JsonNode back = body(mvc.perform(jsonBody(post("/api/auth/login"),
            Map.of("username", user, "password", "maple-lantern-orbit-58"))).andExpect(status().isOk()));
        mvc.perform(auth(get("/api/me"), back.get("token").asString())).andExpect(status().isOk())
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.email").value(owner))
            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.emailVerified")
                .value(true));
        assertThat(jdbcForJobs.queryForObject("SELECT count(*) FROM security_event WHERE type = 'EMAIL_REVERTED' "
            + "AND username = ?", Integer.class, user)).isEqualTo(1);
    }

    private String verifiedAccount(String user, String email) throws Exception {
        JsonNode session = body(mvc.perform(jsonBody(post("/api/auth/register"),
            Map.of("username", user, "password", PW, "email", email))).andExpect(status().isCreated()));
        sendQueuedEmails();
        mvc.perform(jsonBody(post("/api/auth/email/verify"), Map.of("token", lastLink(email, "verify-email"))))
            .andExpect(status().isNoContent());
        return session.get("token").asString();
    }

    private static final Pattern LINK = Pattern.compile("#(verify-email|reset-password|revert-email)=([A-Za-z0-9_-]+)");

    private static String link(String body, String kind) {
        Matcher m = LINK.matcher(body);
        while (m.find()) {
            if (m.group(1).equals(kind)) {
                return m.group(2);
            }
        }
        throw new AssertionError("no " + kind + " link in " + body);
    }

    private static String lastLink(String email, String kind) {
        List<Mail> mails = mailTo(email);
        for (int i = mails.size() - 1; i >= 0; i--) {
            Matcher m = LINK.matcher(mails.get(i).body());
            while (m.find()) {
                if (m.group(1).equals(kind)) {
                    return m.group(2);
                }
            }
        }
        throw new AssertionError("no " + kind + " email to " + email + " in " + mails);
    }
}
