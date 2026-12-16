package com.abhi.dsaledger.sync;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.MediaType;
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

    private final RestClient http;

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
        this.http = http;
    }

    private static ClientHttpRequestFactory timeouts() {
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(Duration.ofSeconds(5));
        f.setReadTimeout(Duration.ofSeconds(15));
        return f;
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
            body = http.post().uri("/graphql")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("query", PROFILE_QUERY, "variables", Map.of("username", username)))
                .retrieve()
                .body(JsonNode.class);
        } catch (RestClientException e) {
            throw new LeetCodeException("LeetCode request failed", e);
        }
        JsonNode about = body == null ? null : body.path("data").path("matchedUser").path("profile").path("aboutMe");
        return about == null || about.isMissingNode() || about.isNull()
            ? java.util.Optional.empty() : java.util.Optional.of(about.asText());
    }

    @Override
    public List<AcceptedSubmission> recentAccepted(String username, int limit) {
        JsonNode body;
        try {
            body = http.post().uri("/graphql")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("query", QUERY, "variables", Map.of("username", username, "limit", limit)))
                .retrieve()
                .body(JsonNode.class);
        } catch (RestClientException e) {
            // Not e.getMessage(): it can carry the upstream response body, which ends up in sync_error and emails.
            throw new LeetCodeException("LeetCode request failed: " + describe(e), e);
        }
        if (body == null) {
            throw new LeetCodeException("LeetCode returned an empty body", true);
        }
        JsonNode errors = body.path("errors");
        if (errors.isArray() && !errors.isEmpty()) {
            throw new LeetCodeException("LeetCode: " + errors.get(0).path("message").asText("unknown error"), false);
        }
        JsonNode list = body.path("data").path("recentAcSubmissionList");
        if (!list.isArray()) {
            throw new LeetCodeException("LeetCode: no submission list for user '" + username + "'", false);
        }
        return java.util.stream.StreamSupport.stream(list.spliterator(), false)
            .map(n -> new AcceptedSubmission(n.path("titleSlug").asText(), n.path("title").asText(),
                Instant.ofEpochSecond(n.path("timestamp").asLong())))
            .filter(s -> !s.titleSlug().isBlank())
            .toList();
    }
}
