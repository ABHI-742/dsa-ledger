package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.config.CorsConfig;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

/** CORS with one allowed frontend origin: it may call the API with a bearer token, nothing else is allowed. */
@TestPropertySource(properties = "dsaledger.cors.allowed-origins=https://app.example, http://localhost:5173")
class CorsIntegrationTest extends IntegrationTestBase {

    private static final String APP = "https://app.example";
    private static final String EVIL = "https://evil.example";

    @Test
    void theAllowedOriginPassesThePreflightForAnAuthenticatedWrite() throws Exception {
        mvc.perform(options("/api/cohorts").header(HttpHeaders.ORIGIN, APP)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "authorization, content-type, idempotency-key"))
            .andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, APP))
            .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS))
            .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_MAX_AGE, "3600"));
    }

    @Test
    void theRealCallWorksAndExposesTheHeadersAClientReads() throws Exception {
        String token = newUser("cors");
        mvc.perform(auth(post("/api/cohorts"), token).header(HttpHeaders.ORIGIN, APP)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("name", "Remote"))))
            .andExpect(status().isCreated())
            .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, APP))
            .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_EXPOSE_HEADERS,
                org.hamcrest.Matchers.containsString("Retry-After")));
        mvc.perform(get("/.well-known/jwks.json").header(HttpHeaders.ORIGIN, "http://localhost:5173"))
            .andExpect(status().isOk())
            .andExpect(header().string(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "http://localhost:5173"));
    }

    @Test
    void anyOtherOriginIsRefused() throws Exception {
        mvc.perform(options("/api/cohorts").header(HttpHeaders.ORIGIN, EVIL)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"))
            .andExpect(status().isForbidden())
            .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
        mvc.perform(get("/api/topics").header(HttpHeaders.ORIGIN, EVIL))
            .andExpect(status().isForbidden())
            .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
    }

    @Test
    void theCookieFlowStaysSameOriginEvenForTheAllowedOrigin() throws Exception {
        // The refresh cookie is used only with X-Token-Transport; that header is never allowed cross-origin.
        mvc.perform(options("/api/auth/refresh").header(HttpHeaders.ORIGIN, APP)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "x-token-transport"))
            .andExpect(status().isForbidden())
            .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));
        // Credentials are never allowed, so a browser will not hand a cross-origin page any cookie-bearing response.
        mvc.perform(options("/api/auth/login").header(HttpHeaders.ORIGIN, APP)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "content-type"))
            .andExpect(status().isOk())
            .andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS));
    }

    @Test
    void methodsOutsideTheListAreRefused() throws Exception {
        mvc.perform(options("/api/cohorts").header(HttpHeaders.ORIGIN, APP)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "TRACE"))
            .andExpect(status().isForbidden());
    }

    @Test
    void originsMustBeExactAndBare() {
        assertThat(new CorsConfig.Properties(List.of(" HTTPS://App.Example ", ""), java.time.Duration.ofHours(1))
            .allowedOrigins()).containsExactly("https://app.example");
        for (String bad : List.of("*", "https://*.example.com", "https://app.example/path", "app.example",
            "ftp://app.example", "https://user@app.example")) {
            assertThatThrownBy(() -> new CorsConfig.Properties(List.of(bad), java.time.Duration.ofHours(1)))
                .as(bad).isInstanceOf(IllegalStateException.class);
        }
    }
}
