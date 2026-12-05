package com.abhi.dsaledger.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.OptionalLong;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class BreachedPasswordsTest {

    // SHA-1("quiet-river-stone-42") split into the 5-character prefix that is sent and the suffix that is not.
    private static final String PW = "quiet-river-stone-42";
    private static final String SHA1 = BreachedPasswords.Hibp.sha1(PW);
    private static final String PREFIX = SHA1.substring(0, 5);
    private static final String SUFFIX = SHA1.substring(5);

    private MockRestServiceServer server;
    private BreachedPasswords.Hibp hibp;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://pwned.test");
        server = MockRestServiceServer.bindTo(builder).build();
        hibp = new BreachedPasswords.Hibp(builder.build(), CircuitBreaker.ofDefaults("hibp"), new SimpleMeterRegistry());
    }

    @Test
    void sendsOnlyTheHashPrefixAndMatchesTheSuffixLocally() {
        server.expect(requestTo("https://pwned.test/range/" + PREFIX)).andExpect(header("Add-Padding", "true"))
            .andRespond(withSuccess("0018A45C4D1DEF81644B54AB7F969B88D65:1\r\n" + SUFFIX + ":4021\r\n",
                MediaType.TEXT_PLAIN));
        assertThat(hibp.timesSeen(PW)).hasValue(4021);
        server.verify();
    }

    @Test
    void paddingEntriesAndMissingSuffixesCountAsNotBreached() {
        server.expect(requestTo("https://pwned.test/range/" + PREFIX))
            .andRespond(withSuccess(SUFFIX + ":0\r\nFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF:12\r\n", MediaType.TEXT_PLAIN));
        assertThat(hibp.timesSeen(PW)).hasValue(0);
    }

    @Test
    void failsOpenWhenTheServiceErrors() {
        server.expect(requestTo("https://pwned.test/range/" + PREFIX)).andRespond(withServerError());
        assertThat(hibp.timesSeen(PW)).isEmpty();
    }

    @Test
    void thePolicyRefusesBreachedPasswordsOnlyAfterTheLocalRulesPass() {
        int[] calls = {0};
        BreachedPasswords breached = p -> {
            calls[0]++;
            return OptionalLong.of(7);
        };
        PasswordPolicy policy = new PasswordPolicy(10,
            new DefaultResourceLoader().getResource(PasswordPolicy.DEFAULT_BLOCKLIST), breached);
        assertThat(policy.check(PW, "maya")).containsExactly("has appeared in a data breach; choose another");
        assertThat(policy.check("short", "maya")).containsExactly("must be at least 10 characters");
        assertThat(calls[0]).as("no network call for a password the local rules already refuse").isEqualTo(1);
    }
}
