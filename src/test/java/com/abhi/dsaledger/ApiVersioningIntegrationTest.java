package com.abhi.dsaledger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.web.client.ApiVersionInserter;

/**
 * API versions come in the API-Version header (Spring Framework 7 API versioning). Written with RestTestClient over
 * the MockMvc of the shared context.
 */
class ApiVersioningIntegrationTest extends IntegrationTestBase {

    private RestTestClient client;

    @BeforeEach
    void client() {
        client = RestTestClient.bindTo(mvc).apiVersionInserter(ApiVersionInserter.useHeader("API-Version")).build();
    }

    @Test
    void withoutAVersionTheRequestGetsVersionOne() {
        client.get().uri("/api/problems?size=1").exchange()
            .expectStatus().isOk()
            .expectBody().jsonPath("$.items").isArray();
    }

    @Test
    void versionOneIsAccepted() {
        client.get().uri("/api/problems?size=1").apiVersion("1").exchange()
            .expectStatus().isOk();
    }

    @Test
    void anUnsupportedVersionIsABadRequestAsProblemJson() {
        client.get().uri("/api/problems?size=1").apiVersion("2").exchange()
            .expectStatus().isBadRequest()
            .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
            .expectHeader().exists("X-Request-Id");
    }

    @Test
    void aVersionThatIsNotANumberIsABadRequest() {
        client.get().uri("/api/problems?size=1").header("API-Version", "latest").exchange()
            .expectStatus().isBadRequest();
    }
}
