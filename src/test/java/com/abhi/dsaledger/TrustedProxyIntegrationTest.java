package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Over a real Tomcat, since the proxy handling lives in its RemoteIpValve, which MockMvc skips. The test
 * client connects from 127.0.0.1, so trusting no proxy here shows what any untrusted client sees: a forged
 * X-Forwarded-For does not change the IP that per-IP limits count.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "server.tomcat.remoteip.internal-proxies=",
    "dsaledger.rate-limit.auth-per-minute=3", "dsaledger.rate-limit.auth-burst=3",
    "dsaledger.rate-limit.routes-enabled=false",
    "dsaledger.password.bcrypt-strength=4", "dsaledger.password.allow-low-cost=true",
    "dsaledger.password.breach-check=off", "dsaledger.jwt.allow-generated-key=true",
    "dsaledger.admin.require-password-change=false"})
class TrustedProxyIntegrationTest extends IntegrationTestBase {

    @LocalServerPort
    int port;

    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.data.redis.core.StringRedisTemplate redis;

    @Test
    void aForgedForwardedForDoesNotDodgeTheIpLimit() throws Exception {
        redis.delete(redis.keys("dsaledger:rl:auth:ip:*")); // other test classes share this Redis
        HttpClient http = HttpClient.newHttpClient();
        List<Integer> codes = new ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            String body = "{\"username\":\"nobody-" + UUID.randomUUID().toString().substring(0, 8)
                + "\",\"password\":\"wrong-password-1\"}";
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/auth/login"))
                .header("Content-Type", "application/json")
                .header("X-Forwarded-For", "198.51.100." + i) // a different "client" every time
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            codes.add(http.send(req, HttpResponse.BodyHandlers.discarding()).statusCode());
        }
        assertThat(codes).containsExactly(401, 401, 401, 429, 429);
    }
}
