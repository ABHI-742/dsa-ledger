package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.SequenceInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Over a real Tomcat: a body sent without Content-Length (chunked) cannot be refused up front, so it is
 * counted as it is read and refused with 413 once it passes the limit. MockMvc always knows the length.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "dsaledger.request-limits.max-body=64KB",
    "dsaledger.password.bcrypt-strength=4", "dsaledger.password.allow-low-cost=true",
    "dsaledger.password.breach-check=off", "dsaledger.jwt.allow-generated-key=true",
    "dsaledger.admin.require-password-change=false"})
class RequestSizeOverTomcatIntegrationTest extends IntegrationTestBase {

    @LocalServerPort
    int port;

    private HttpResponse<String> postCohort(String token, HttpRequest.BodyPublisher body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/cohorts"))
            .header("Content-Type", "application/json").header("Authorization", "Bearer " + token)
            .POST(body).build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest.BodyPublisher chunked(int fillerBytes) {
        byte[] filler = new byte[fillerBytes];
        Arrays.fill(filler, (byte) 'a');
        return HttpRequest.BodyPublishers.ofInputStream(() -> new SequenceInputStream(new SequenceInputStream(
            new ByteArrayInputStream("{\"name\":\"".getBytes(StandardCharsets.UTF_8)), new ByteArrayInputStream(filler)),
            new ByteArrayInputStream("\"}".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void aChunkedBodyIsCutOffAtTheLimit() throws Exception {
        String token = newUser("chunk");
        HttpResponse<String> big = postCohort(token, chunked(200_000));
        assertThat(big.statusCode()).isEqualTo(413);
        assertThat(big.body()).contains("requestId").contains("larger than");

        HttpResponse<String> small = postCohort(token, chunked(20)); // same path, under the limit: still works
        assertThat(small.statusCode()).isEqualTo(201);
    }

    @Test
    void aDeclaredLengthOverTheLimitIsRefusedAtOnce() throws Exception {
        HttpResponse<String> r = postCohort(newUser("length"),
            HttpRequest.BodyPublishers.ofString("{\"name\":\"" + "a".repeat(100_000) + "\"}"));
        assertThat(r.statusCode()).isEqualTo(413);
    }
}
