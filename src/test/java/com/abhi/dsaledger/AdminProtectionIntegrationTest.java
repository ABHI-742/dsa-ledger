package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.UUID;

import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.auth.PasswordPolicy;
import com.abhi.dsaledger.config.AdminBootstrap;
import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.user.AppUserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;

/** The bootstrap admin's password must pass the policy and must be changed at first login. */
class AdminProtectionIntegrationTest extends IntegrationTestBase {

    @Autowired
    DsaLedgerProperties props;
    @Autowired
    AppUserRepository users;
    @Autowired
    PasswordEncoder encoder;
    @Autowired
    PasswordPolicy policy;
    @Autowired
    SecurityAudit audit;

    private AdminBootstrap bootstrap(String username, String password, boolean requireChange) {
        DsaLedgerProperties p = new DsaLedgerProperties(props.jwt(),
            new DsaLedgerProperties.Admin(username, password, requireChange), props.leetcode(), props.rag(),
            props.embedding(), props.llm(), props.jobs(), props.rateLimit(), props.password(), props.loginProtection(),
            props.account(), props.mail(), props.audit(), props.agent(), props.ragCache(), props.notifications());
        return new AdminBootstrap(p, users, encoder, policy, audit);
    }

    @Test
    void aWeakBootstrapPasswordStopsStartup() {
        String name = "boss-" + UUID.randomUUID().toString().substring(0, 6);
        assertThatThrownBy(() -> bootstrap(name, "change-me", true).run(null))
            .hasMessageContaining("ADMIN_PASSWORD does not meet the password policy")
            .hasMessageContaining("at least 10 characters");
        assertThatThrownBy(() -> bootstrap(name, name + "-password", true).run(null))
            .hasMessageContaining("must not contain the username");
        assertThat(users.existsByUsernameIgnoreCase(name)).isFalse();
    }

    @Test
    void theBootstrapAdminMustChangeItsPasswordBeforeDoingAnythingElse() throws Exception {
        String name = "boss-" + UUID.randomUUID().toString().substring(0, 6);
        String initial = "granite-orbit-sparrow-55";
        bootstrap(name, initial, true).run(null);

        JsonNode first = body(mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", name, "password", initial)))
            .andExpect(status().isOk()).andExpect(jsonPath("$.passwordChangeRequired").value(true)));
        String limited = first.get("token").asText();
        // Admin rights and everything else are on hold...
        mvc.perform(auth(get("/api/admin/jobs/stats"), limited)).andExpect(status().isForbidden())
            .andExpect(jsonPath("$.detail").value("change your password first (POST /api/me/password); this token "
                + "allows nothing else"));
        mvc.perform(auth(get("/api/me/solved"), limited)).andExpect(status().isForbidden());
        // ...except reading the profile and changing the password.
        mvc.perform(auth(get("/api/me"), limited)).andExpect(status().isOk())
            .andExpect(jsonPath("$.passwordChangeRequired").value(true));
        JsonNode changed = body(mvc.perform(auth(jsonBody(post("/api/me/password"),
            Map.of("currentPassword", initial, "newPassword", "violet-canyon-ember-12")), limited))
            .andExpect(status().isOk()).andExpect(jsonPath("$.passwordChangeRequired").value(false)));
        mvc.perform(auth(get("/api/admin/jobs/stats"), changed.get("token").asText())).andExpect(status().isOk());
        mvc.perform(auth(get("/api/me"), limited)).andExpect(status().isUnauthorized());
    }

    @Test
    void theForcedChangeCanBeTurnedOffForAutomation() throws Exception {
        String name = "bot-" + UUID.randomUUID().toString().substring(0, 6);
        bootstrap(name, "granite-orbit-sparrow-55", false).run(null);
        mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", name, "password", "granite-orbit-sparrow-55")))
            .andExpect(status().isOk()).andExpect(jsonPath("$.passwordChangeRequired").value(false));
    }
}
