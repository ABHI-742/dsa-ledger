package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import com.abhi.dsaledger.ratelimit.RateLimiter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = {"dsaledger.rate-limit.auth-per-minute=3", "dsaledger.rate-limit.auth-burst=3",
    "dsaledger.rate-limit.refresh-per-minute=5", "dsaledger.rate-limit.refresh-burst=5"})
class RateLimitIntegrationTest extends IntegrationTestBase {

    @Autowired
    RateLimiter limiter;

    @Test
    void loginIsLimitedPerClientIpWithRetryAfter() throws Exception {
        String ip = "203.0.113." + (int) (Math.random() * 200 + 1);
        Map<String, String> creds = Map.of("username", "nobody-" + UUID.randomUUID().toString().substring(0, 8), "password", "wrong-password");
        for (int i = 0; i < 3; i++) {
            mvc.perform(jsonBody(post("/api/auth/login"), creds).with(r -> { r.setRemoteAddr(ip); return r; }))
                .andExpect(status().isUnauthorized());
        }
        mvc.perform(jsonBody(post("/api/auth/login"), creds).with(r -> { r.setRemoteAddr(ip); return r; }))
            .andExpect(status().isTooManyRequests())
            .andExpect(header().string("Retry-After", "20"))
            .andExpect(jsonPath("$.title").value("Too Many Requests"));
        // Another client is unaffected.
        mvc.perform(jsonBody(post("/api/auth/login"), creds).with(r -> { r.setRemoteAddr("198.51.100.7"); return r; }))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void refreshHasItsOwnBucketSoPageLoadsDoNotUseUpLogins() throws Exception {
        String ip = "192.0.2." + (int) (Math.random() * 200 + 1);
        Map<String, String> bogus = Map.of("refreshToken", "not-a-real-token");
        for (int i = 0; i < 5; i++) {
            mvc.perform(jsonBody(post("/api/auth/refresh"), bogus).with(r -> { r.setRemoteAddr(ip); return r; }))
                .andExpect(status().isUnauthorized());
        }
        mvc.perform(jsonBody(post("/api/auth/refresh"), bogus).with(r -> { r.setRemoteAddr(ip); return r; }))
            .andExpect(status().isTooManyRequests())
            .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.startsWith("rate limit 'refresh' exceeded")));
        // Five refreshes later, the same client can still log in: the login allowance is untouched.
        Map<String, String> creds = Map.of("username", "nobody-" + UUID.randomUUID().toString().substring(0, 8),
            "password", "wrong-password");
        mvc.perform(jsonBody(post("/api/auth/login"), creds).with(r -> { r.setRemoteAddr(ip); return r; }))
            .andExpect(status().isUnauthorized());
    }

    @Test
    void theLuaScriptKeepsStateInRedis() {
        RateLimiter.Limit limit = new RateLimiter.Limit("test", 2, Duration.ofMinutes(1), 2);
        String client = UUID.randomUUID().toString();
        assertThat(limiter.check(limit, client).allowed()).isTrue();
        assertThat(limiter.check(limit, client).allowed()).isTrue();
        RateLimiter.Result third = limiter.check(limit, client);
        assertThat(third.allowed()).isFalse();
        assertThat(third.store()).isEqualTo("redis");
        assertThat(third.retryAfterMillis()).isBetween(29_000L, 30_000L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void fallsBackToMemoryWhenRedisIsDown() {
        StringRedisTemplate broken = mock(StringRedisTemplate.class);
        when(broken.execute(any(RedisScript.class), anyList(), any(Object[].class)))
            .thenThrow(new RedisConnectionFailureException("down"));
        RateLimiter local = new RateLimiter(broken, new SimpleMeterRegistry());
        RateLimiter.Limit limit = new RateLimiter.Limit("test", 1, Duration.ofMinutes(1), 1);
        RateLimiter.Result first = local.check(limit, "c");
        assertThat(first.allowed()).isTrue();
        assertThat(first.store()).isEqualTo("memory");
        assertThat(local.check(limit, "c").allowed()).isFalse();
    }
}
