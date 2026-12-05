package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

/** Browser security headers: a strict CSP for the page and API, a looser one for Swagger UI, HSTS on HTTPS only. */
class SecurityHeadersIntegrationTest extends IntegrationTestBase {

    private static final String STRICT_CSP = "default-src 'none'; script-src 'self'; style-src 'self'; "
        + "img-src 'self' data:; connect-src 'self'; font-src 'self'; manifest-src 'self'; base-uri 'none'; "
        + "form-action 'self'; frame-ancestors 'none'";

    @Test
    void thePageGetsAStrictPolicyAndTheOtherHeaders() throws Exception {
        mvc.perform(get("/")).andExpect(status().isOk())
            .andExpect(header().string("Content-Security-Policy", STRICT_CSP))
            .andExpect(header().string("Referrer-Policy", "no-referrer"))
            .andExpect(header().string("Cross-Origin-Opener-Policy", "same-origin"))
            .andExpect(header().string("Cross-Origin-Resource-Policy", "same-origin"))
            .andExpect(header().string("X-Frame-Options", "DENY"))
            .andExpect(header().string("X-Content-Type-Options", "nosniff"))
            .andExpect(header().string("Permissions-Policy", org.hamcrest.Matchers.containsString("camera=()")));
    }

    @Test
    void apiResponsesAndErrorsCarryThemToo() throws Exception {
        mvc.perform(get("/api/topics")).andExpect(status().isOk())
            .andExpect(header().string("Content-Security-Policy", STRICT_CSP));
        mvc.perform(get("/api/me")).andExpect(status().isUnauthorized())
            .andExpect(header().string("Content-Security-Policy", STRICT_CSP))
            .andExpect(header().string("Referrer-Policy", "no-referrer"));
    }

    @Test
    void swaggerUiMayStyleInlineButNotScriptInline() throws Exception {
        MvcResult r = mvc.perform(get("/swagger-ui/index.html")).andExpect(status().isOk()).andReturn();
        String csp = r.getResponse().getHeader("Content-Security-Policy");
        assertThat(csp).contains("style-src 'self' 'unsafe-inline'").contains("script-src 'self';")
            .doesNotContain("'unsafe-eval'");
        assertThat(csp.split("script-src")[1].split(";")[0]).doesNotContain("unsafe-inline");
    }

    @Test
    void withNoOriginsConfiguredCrossOriginCallsGetNoCorsHeaders() throws Exception {
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options("/api/topics")
                .header("Origin", "https://app.example").header("Access-Control-Request-Method", "GET"))
            .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
        mvc.perform(get("/api/topics").header("Origin", "https://app.example"))
            .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
    }

    @Test
    void hstsIsSentOverHttpsOnly() throws Exception {
        mvc.perform(get("/")).andExpect(header().doesNotExist("Strict-Transport-Security"));
        mvc.perform(get("/").secure(true))
            .andExpect(header().string("Strict-Transport-Security", "max-age=31536000"));
    }

    @Test
    void theWebPageHasNoInlineScriptOrStyleTheStrictPolicyWouldBlock() throws Exception {
        String html = mvc.perform(get("/index.html")).andReturn().getResponse().getContentAsString();
        assertThat(html.split("<script", -1).length).as("every script tag loads a file")
            .isEqualTo(html.split("<script src=\"/", -1).length);
        assertThat(html).doesNotContain("<style").doesNotContainPattern("\sstyle=")
            .doesNotContainPattern("\son[a-z]+=");
    }
}
