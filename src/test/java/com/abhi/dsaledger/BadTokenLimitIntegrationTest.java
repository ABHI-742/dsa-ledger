package com.abhi.dsaledger;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Rejected access tokens are limited per client IP, before the token check, so a client cannot send bad tokens
 * without end (each one used to cost a signature check and a 401, with no limit applying).
 */
@TestPropertySource(properties = {"dsaledger.rate-limit.bad-token-per-minute=3",
    "dsaledger.rate-limit.bad-token-burst=3"})
class BadTokenLimitIntegrationTest extends IntegrationTestBase {

    private static String randomIp() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        return "203.0." + r.nextInt(1, 255) + "." + r.nextInt(1, 255);
    }

    private static MockHttpServletRequestBuilder from(MockHttpServletRequestBuilder req, String ip) {
        return req.with(r -> {
            r.setRemoteAddr(ip);
            return r;
        });
    }

    @Test
    void badTokensFromOneIpAreCutOffBeforeTheyAreChecked() throws Exception {
        String ip = randomIp();
        String valid = newUser("badtok");
        String forged = valid.substring(0, valid.lastIndexOf('.') + 1) + "AAAA";

        for (int i = 0; i < 3; i++) {
            mvc.perform(from(auth(get("/api/me"), forged), ip)).andExpect(status().isUnauthorized());
        }
        mvc.perform(from(auth(get("/api/me"), forged), ip))
            .andExpect(status().isTooManyRequests())
            .andExpect(header().string("Retry-After", "20"))
            .andExpect(jsonPath("$.detail").value(Matchers.startsWith("rate limit 'bad-token' exceeded")));

        // While locked out, that IP's bearer requests are refused unchecked, valid ones included...
        mvc.perform(from(auth(get("/api/me"), valid), ip)).andExpect(status().isTooManyRequests());
        // ...but it can still use public reads and sign in, which carry no token.
        mvc.perform(from(get("/api/problems"), ip)).andExpect(status().isOk());
        mvc.perform(from(jsonBody(post("/api/auth/login"),
                Map.of("username", "nobody-" + UUID.randomUUID().toString().substring(0, 8),
                    "password", "wrong-password")), ip))
            .andExpect(status().isUnauthorized());
        // Other clients are unaffected.
        mvc.perform(from(auth(get("/api/me"), valid), randomIp())).andExpect(status().isOk());
    }

    @Test
    void validTokensAreNeverCharged() throws Exception {
        String ip = randomIp();
        String valid = newUser("goodtok");
        for (int i = 0; i < 10; i++) {
            mvc.perform(from(auth(get("/api/me"), valid), ip)).andExpect(status().isOk());
        }
        // The whole allowance is still there.
        String forged = valid.substring(0, valid.lastIndexOf('.') + 1) + "AAAA";
        for (int i = 0; i < 3; i++) {
            mvc.perform(from(auth(get("/api/me"), forged), ip)).andExpect(status().isUnauthorized());
        }
    }

    @Test
    void aTokenFromAnEndedSessionCountsAsBad() throws Exception {
        String ip = randomIp();
        Tokens t = login();
        mvc.perform(jsonBody(post("/api/auth/logout"), Map.of("refreshToken", t.refresh())))
            .andExpect(status().is2xxSuccessful());
        for (int i = 0; i < 3; i++) {
            mvc.perform(from(auth(get("/api/me"), t.access()), ip)).andExpect(status().isUnauthorized());
        }
        mvc.perform(from(auth(get("/api/me"), t.access()), ip)).andExpect(status().isTooManyRequests());
    }

    private record Tokens(String access, String refresh) {
    }

    private Tokens login() throws Exception {
        String name = "ended-" + UUID.randomUUID().toString().substring(0, 8);
        var body = body(mvc.perform(jsonBody(post("/api/auth/register"),
                Map.of("username", name, "password", "quiet-river-stone-42")))
            .andExpect(status().isCreated()));
        return new Tokens(body.get("token").asString(), body.get("refreshToken").asString());
    }
}
