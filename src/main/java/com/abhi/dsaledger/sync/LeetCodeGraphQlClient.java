package com.abhi.dsaledger.sync;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import tools.jackson.databind.JsonNode;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Reads LeetCode's public GraphQL "recent accepted submissions" list. It needs only the public username
 * (no session cookie), and LeetCode caps it at the most recent 20 accepted submissions.
 */
@Component
public class LeetCodeGraphQlClient implements LeetCodeClient {

    static final String QUERY = """
        query recentAc($username: String!, $limit: Int!) {
          recentAcSubmissionList(username: $username, limit: $limit) { title titleSlug timestamp }
        }""";

    static final String PROFILE_QUERY = """
        query profile($username: String!) {
          matchedUser(username: $username) { profile { aboutMe } }
        }""";

    /**
     * Network errors and gateway errors (502, 503, 504) are usually momentary: two more tries, 300 ms then 600 ms
     * apart (plus jitter). Other errors, a 500 or a 4xx, fail at once; the sync job has its own slower retries.
     */
    private static final RetryTemplate RETRY = new RetryTemplate(RetryPolicy.builder()
        .maxRetries(2)
        .delay(Duration.ofMillis(300))
        .multiplier(2)
        .jitter(Duration.ofMillis(100))
        .predicate(LeetCodeGraphQlClient::isTransient)
        .build());

    private final LeetCodeApi api;

    @org.springframework.beans.factory.annotation.Autowired
    public LeetCodeGraphQlClient(RestClient.Builder builder, DsaLedgerProperties props) {
        this(builder.clone()
            .baseUrl(props.leetcode().baseUrl())
            .requestFactory(timeouts())
            .defaultHeader("Referer", props.leetcode().baseUrl())
            .defaultHeader("User-Agent", "dsa-ledger")
            .build());
    }

    /** For tests: a client whose RestClient is already bound to a base URL (and possibly a mock server). */
    LeetCodeGraphQlClient(RestClient http) {
        this.api = com.abhi.dsaledger.config.HttpServices.client(http, LeetCodeApi.class);
    }

    private static ClientHttpRequestFactory timeouts() {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(Duration.ofSeconds(5));
        f.setReadTimeout(Duration.ofSeconds(15));
        return f;
    }

    private static boolean isTransient(Throwable e) {
        if (e instanceof org.springframework.web.client.ResourceAccessException) {
            return true;
        }
        return e instanceof org.springframework.web.client.HttpServerErrorException s
            && (s.getStatusCode().value() == 502 || s.getStatusCode().value() == 503 || s.getStatusCode().value() == 504);
    }

    private JsonNode graphql(Map<String, Object> request) {
        return RETRY.invoke(() -> api.graphql(request));
    }

    private static String describe(RestClientException e) {
        if (e instanceof org.springframework.web.client.RestClientResponseException r) {
            return "HTTP " + r.getStatusCode().value();
        }
        return e instanceof org.springframework.web.client.ResourceAccessException ? "network error" : "request error";
    }

    @Override
    public java.util.Optional<String> aboutMe(String username) {
        JsonNode body;
        try {
            body = graphql(Map.of("query", PROFILE_QUERY, "variables", Map.of("username", username)));
        } catch (RestClientException e) {
            throw new LeetCodeException("LeetCode request failed", e);
        }
        JsonNode about = body == null ? null : body.path("data").path("matchedUser").path("profile").path("aboutMe");
        return about == null || about.isMissingNode() || about.isNull()
            ? java.util.Optional.empty() : java.util.Optional.of(about.asString());
    }

    @Override
    public List<AcceptedSubmission> recentAccepted(String username, int limit) {
        JsonNode body;
        try {
            body = graphql(Map.of("query", QUERY, "variables", Map.of("username", username, "limit", limit)));
        } catch (RestClientException e) {
            // Not e.getMessage(): it can carry the upstream response body, which ends up in sync_error and emails.
            throw new LeetCodeException("LeetCode request failed: " + describe(e), e);
        }
        if (body == null) {
            throw new LeetCodeException("LeetCode returned an empty body", true);
        }
        JsonNode errors = body.path("errors");
        if (errors.isArray() && !errors.isEmpty()) {
            throw new LeetCodeException("LeetCode: " + errors.get(0).path("message").asString("unknown error"), false);
        }
        JsonNode list = body.path("data").path("recentAcSubmissionList");
        if (!list.isArray()) {
            throw new LeetCodeException("LeetCode: no submission list for user '" + username + "'", false);
        }
        return java.util.stream.StreamSupport.stream(list.spliterator(), false)
            .map(n -> new AcceptedSubmission(n.path("titleSlug").asString(), n.path("title").asString(),
                Instant.ofEpochSecond(n.path("timestamp").asLong())))
            .filter(s -> !s.titleSlug().isBlank())
            .toList();
    }
}
