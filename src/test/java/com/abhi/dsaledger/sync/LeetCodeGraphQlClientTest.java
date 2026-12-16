package com.abhi.dsaledger.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.time.Instant;

import com.abhi.dsaledger.sync.LeetCodeClient.AcceptedSubmission;
import com.abhi.dsaledger.sync.LeetCodeClient.LeetCodeException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class LeetCodeGraphQlClientTest {

    private MockRestServiceServer server;
    private LeetCodeGraphQlClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl("https://lc.test");
        server = MockRestServiceServer.bindTo(builder).build();
        client = new LeetCodeGraphQlClient(builder.build());
    }

    @Test
    void sendsTheQueryAndParsesSubmissions() {
        server.expect(requestTo("https://lc.test/graphql"))
            .andExpect(method(HttpMethod.POST))
            .andExpect(jsonPath("$.variables.username").value("someone"))
            .andExpect(jsonPath("$.variables.limit").value(20))
            .andExpect(jsonPath("$.query").value(org.hamcrest.Matchers.containsString("recentAcSubmissionList")))
            .andRespond(withSuccess("""
                {"data":{"recentAcSubmissionList":[
                  {"title":"Two Sum","titleSlug":"two-sum","timestamp":"1764806400"},
                  {"title":"Blank","titleSlug":"","timestamp":"1764806400"}
                ]}}""", MediaType.APPLICATION_JSON));

        assertThat(client.recentAccepted("someone", 20))
            .containsExactly(new AcceptedSubmission("two-sum", "Two Sum", Instant.ofEpochSecond(1764806400)));
        server.verify();
    }

    @Test
    void graphQlErrorsBecomeLeetCodeException() {
        server.expect(requestTo("https://lc.test/graphql"))
            .andRespond(withSuccess("""
                {"errors":[{"message":"That user does not exist."}],"data":{"recentAcSubmissionList":null}}""",
                MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.recentAccepted("ghost", 20))
            .isInstanceOfSatisfying(LeetCodeException.class, e -> org.assertj.core.api.Assertions.assertThat(e.retryable()).isFalse())
            .hasMessageContaining("does not exist");
    }

    @Test
    void missingListAndHttpErrorsBecomeLeetCodeException() {
        server.expect(requestTo("https://lc.test/graphql"))
            .andRespond(withSuccess("{\"data\":{}}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> client.recentAccepted("x", 20)).isInstanceOf(LeetCodeException.class);

        server.reset();
        server.expect(requestTo("https://lc.test/graphql")).andRespond(withServerError());
        assertThatThrownBy(() -> client.recentAccepted("x", 20))
            .isInstanceOfSatisfying(LeetCodeException.class, e -> org.assertj.core.api.Assertions.assertThat(e.retryable()).isTrue())
            .hasMessageContaining("request failed");
    }

    @Test
    void aGatewayErrorIsRetriedAndTheSecondTryCounts() {
        server.expect(requestTo("https://lc.test/graphql")).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        server.expect(requestTo("https://lc.test/graphql")).andRespond(withSuccess("""
            {"data":{"recentAcSubmissionList":[{"title":"Two Sum","titleSlug":"two-sum","timestamp":"1764806400"}]}}""",
            MediaType.APPLICATION_JSON));
        assertThat(client.recentAccepted("someone", 20)).hasSize(1);
        server.verify();
    }

    @Test
    void aGatewayErrorThatPersistsFailsAfterThreeTries() {
        server.expect(ExpectedCount.times(3), requestTo("https://lc.test/graphql"))
            .andRespond(withStatus(HttpStatus.BAD_GATEWAY));
        assertThatThrownBy(() -> client.recentAccepted("x", 20))
            .isInstanceOfSatisfying(LeetCodeException.class, e -> assertThat(e.retryable()).isTrue())
            .hasMessageContaining("HTTP 502");
        server.verify();
    }
}
