package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

/** Email verification and forgotten-password reset, end to end through the mail job. */
class AccountRecoveryIntegrationTest extends IntegrationTestBase {

    private static final String PW = "quiet-river-stone-42";
    private static final String NEW_PW = "copper-harbor-willow-3";
    private static final Pattern LINK = Pattern.compile("#(verify-email|reset-password)=([A-Za-z0-9_-]+)");

    private record Account(String username, String email, JsonNode session) {
    }

    private Account register(boolean verify) throws Exception {
        String user = "rec-" + UUID.randomUUID().toString().substring(0, 8);
        String email = user + "@example.test";
        JsonNode session = body(mvc.perform(jsonBody(post("/api/auth/register"),
            Map.of("username", user, "password", PW, "email", email))).andExpect(status().isCreated()));
        if (verify) {
            sendQueuedEmails();
            mvc.perform(jsonBody(post("/api/auth/email/verify"), Map.of("token", lastToken(email, "verify-email"))))
                .andExpect(status().isNoContent());
        }
        return new Account(user, email, session);
    }

    private static String lastToken(String email, String kind) {
        List<Mail> mails = mailTo(email);
        for (int i = mails.size() - 1; i >= 0; i--) {
            Matcher m = LINK.matcher(mails.get(i).body());
            if (m.find() && m.group(1).equals(kind)) {
                return m.group(2);
            }
        }
        throw new AssertionError("no " + kind + " email to " + email + " in " + mails);
    }

    private void requestReset(String email) throws Exception {
        mvc.perform(jsonBody(post("/api/auth/password-reset"), Map.of("email", email)))
            .andExpect(status().isAccepted())
            .andExpect(jsonPath("$.message").value("if the address is verified on an account, a reset link is on its way"));
    }

    @Test
    void registeringWithAnEmailSendsAVerificationLink() throws Exception {
        Account a = register(false);
        mvc.perform(auth(get("/api/me"), a.session().get("token").asText()))
            .andExpect(jsonPath("$.email").value(a.email())).andExpect(jsonPath("$.emailVerified").value(false));
        sendQueuedEmails();
        String token = lastToken(a.email(), "verify-email");
        mvc.perform(jsonBody(post("/api/auth/email/verify"), Map.of("token", token))).andExpect(status().isNoContent());
        mvc.perform(auth(get("/api/me"), a.session().get("token").asText()))
            .andExpect(jsonPath("$.emailVerified").value(true));
        mvc.perform(jsonBody(post("/api/auth/email/verify"), Map.of("token", token)))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail").value("the link is invalid or has expired"));
    }

    @Test
    void aResetLinkSetsANewPasswordEndsEverySessionAndWorksOnce() throws Exception {
        Account a = register(true);
        requestReset(a.email().toUpperCase()); // addresses compare case-insensitively
        sendQueuedEmails();
        String token = lastToken(a.email(), "reset-password");
        assertThat(mailTo(a.email()).getLast().subject()).isEqualTo("Reset your DSA Ledger password");

        JsonNode weak = body(mvc.perform(jsonBody(post("/api/auth/password-reset/confirm"),
            Map.of("token", token, "newPassword", "Password123"))).andExpect(status().isBadRequest()));
        assertThat(weak.get("errors").toString()).contains("newPassword").contains("is too common");

        mvc.perform(jsonBody(post("/api/auth/password-reset/confirm"), Map.of("token", token, "newPassword", NEW_PW)))
            .andExpect(status().isNoContent());
        mvc.perform(auth(get("/api/me"), a.session().get("token").asText())).andExpect(status().isUnauthorized());
        mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", a.username(), "password", PW)))
            .andExpect(status().isUnauthorized());
        mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", a.username(), "password", NEW_PW)))
            .andExpect(status().isOk());
        mvc.perform(jsonBody(post("/api/auth/password-reset/confirm"),
            Map.of("token", token, "newPassword", "another-fine-phrase-9"))).andExpect(status().isBadRequest());

        sendQueuedEmails();
        assertThat(mailTo(a.email()).getLast().subject()).isEqualTo("Your DSA Ledger password was changed");
    }

    @Test
    void unknownAndUnverifiedAddressesGetTheSameAnswerAndNoEmail() throws Exception {
        String nobody = "nobody-" + UUID.randomUUID().toString().substring(0, 8) + "@example.test";
        requestReset(nobody);
        Account unverified = register(false);
        sendQueuedEmails(); // the verification email
        int before = mailTo(unverified.email()).size();
        requestReset(unverified.email());
        sendQueuedEmails();
        assertThat(mailTo(nobody)).isEmpty();
        assertThat(mailTo(unverified.email())).hasSize(before);
    }

    @Test
    void onlyTheNewestLinkWorksAndExpiredLinksAreRefused() throws Exception {
        Account a = register(true);
        requestReset(a.email());
        sendQueuedEmails();
        String first = lastToken(a.email(), "reset-password");
        requestReset(a.email());
        sendQueuedEmails();
        String second = lastToken(a.email(), "reset-password");
        assertThat(second).isNotEqualTo(first);
        mvc.perform(jsonBody(post("/api/auth/password-reset/confirm"), Map.of("token", first, "newPassword", NEW_PW)))
            .andExpect(status().isBadRequest());

        jdbcForJobs.update("UPDATE account_token SET expires_at = now() - interval '1 minute' WHERE used_at IS NULL "
            + "AND user_id = (SELECT id FROM app_user WHERE username = ?)", a.username());
        mvc.perform(jsonBody(post("/api/auth/password-reset/confirm"), Map.of("token", second, "newPassword", NEW_PW)))
            .andExpect(status().isBadRequest());
    }

    @Test
    void resetRequestsPerAddressAreCapped() throws Exception {
        Account a = register(true);
        int before = mailTo(a.email()).size();
        for (int i = 0; i < 5; i++) {
            requestReset(a.email()); // always 202
            sendQueuedEmails();
        }
        assertThat(mailTo(a.email()).size() - before).isEqualTo(3);
    }

    @Test
    void changingTheEmailNeedsThePasswordAndCancelsLinksToTheOldAddress() throws Exception {
        Account a = register(true);
        requestReset(a.email());
        sendQueuedEmails();
        String oldLink = lastToken(a.email(), "reset-password");
        String token = a.session().get("token").asText();
        String newEmail = "new-" + a.email();

        mvc.perform(auth(jsonBody(put("/api/me/email"), Map.of("email", newEmail, "currentPassword", "wrong-pass-1")),
            token)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.errors[0].field").value("currentPassword"));
        mvc.perform(auth(jsonBody(put("/api/me/email"), Map.of("email", newEmail, "currentPassword", PW)), token))
            .andExpect(status().isAccepted());
        mvc.perform(auth(get("/api/me"), token)).andExpect(jsonPath("$.email").value(newEmail))
            .andExpect(jsonPath("$.emailVerified").value(false));
        mvc.perform(jsonBody(post("/api/auth/password-reset/confirm"), Map.of("token", oldLink, "newPassword", NEW_PW)))
            .andExpect(status().isBadRequest());
        sendQueuedEmails();
        mvc.perform(jsonBody(post("/api/auth/email/verify"), Map.of("token", lastToken(newEmail, "verify-email"))))
            .andExpect(status().isNoContent());
    }

    @Test
    void anAddressCanBeVerifiedOnOneAccountOnly() throws Exception {
        Account first = register(true);
        String user = "rec-" + UUID.randomUUID().toString().substring(0, 8);
        mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", user, "password", PW,
            "email", first.email().toUpperCase()))).andExpect(status().isCreated());
        sendQueuedEmails();
        mvc.perform(jsonBody(post("/api/auth/email/verify"),
            Map.of("token", lastToken(first.email(), "verify-email")))).andExpect(status().isConflict());
    }
}
