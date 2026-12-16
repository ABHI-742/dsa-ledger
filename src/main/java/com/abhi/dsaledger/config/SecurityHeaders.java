package com.abhi.dsaledger.config;

import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.web.header.writers.ContentSecurityPolicyHeaderWriter;
import org.springframework.security.web.header.writers.CrossOriginOpenerPolicyHeaderWriter.CrossOriginOpenerPolicy;
import org.springframework.security.web.header.writers.CrossOriginResourcePolicyHeaderWriter.CrossOriginResourcePolicy;
import org.springframework.security.web.header.writers.DelegatingRequestMatcherHeaderWriter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.NegatedRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

/**
 * Browser security headers on every response, on top of Spring Security's defaults
 * ({@code X-Content-Type-Options: nosniff}, {@code X-Frame-Options: DENY}, no-cache on responses).
 *
 * <ul>
 *   <li><b>Content-Security-Policy.</b> The web page loads its one script and one stylesheet from this origin and
 *       has no inline script, style or event handler, so the policy allows nothing else: an injected
 *       {@code <script>}, inline handler or {@code javascript:} link does not run, and the page can only call
 *       this API. Swagger UI styles elements inline, so its pages get a policy that also allows inline styles
 *       (not scripts).</li>
 *   <li><b>Strict-Transport-Security</b>, one year. Spring sends it only on HTTPS requests; behind TLS-terminating
 *       ingress that means requests a trusted proxy marked {@code X-Forwarded-Proto: https}. Subdomains are not
 *       included, since this app may not own its domain's other hosts.</li>
 *   <li><b>Referrer-Policy: no-referrer.</b> Opening a problem or lecture link tells that site nothing about
 *       the page it came from.</li>
 *   <li><b>Permissions-Policy</b> turns off browser features the page never uses (camera, microphone,
 *       location, payment, USB, ...), so injected code cannot ask for them.</li>
 *   <li><b>Cross-Origin-Opener-Policy</b> and <b>-Resource-Policy: same-origin.</b> Other sites cannot keep a
 *       handle on our window, or embed our responses as images or scripts.</li>
 * </ul>
 * Cross-origin access is decided separately, by the allow-list in {@link CorsConfig}.
 */
final class SecurityHeaders {

    static final String APP_CSP = String.join("; ",
        "default-src 'none'",
        "script-src 'self'",
        "style-src 'self'",
        "img-src 'self' data:",
        "connect-src 'self'",
        "font-src 'self'",
        "manifest-src 'self'",
        "base-uri 'none'",
        "form-action 'self'",
        "frame-ancestors 'none'");

    static final String SWAGGER_CSP = String.join("; ",
        "default-src 'none'",
        "script-src 'self'",
        "style-src 'self' 'unsafe-inline'",
        "img-src 'self' data:",
        "connect-src 'self'",
        "font-src 'self'",
        "base-uri 'none'",
        "form-action 'self'",
        "frame-ancestors 'none'");

    static final String PERMISSIONS_POLICY = String.join(", ",
        "accelerometer=()", "autoplay=()", "camera=()", "display-capture=()", "geolocation=()", "gyroscope=()",
        "magnetometer=()", "microphone=()", "payment=()", "usb=()", "browsing-topics=()");

    static final long HSTS_MAX_AGE_SECONDS = 365L * 24 * 3600;

    private static final RequestMatcher SWAGGER = new OrRequestMatcher(
        PathPatternRequestMatcher.withDefaults().matcher("/swagger-ui/**"),
        PathPatternRequestMatcher.withDefaults().matcher("/swagger-ui.html"),
        PathPatternRequestMatcher.withDefaults().matcher("/v3/api-docs/**"));

    private SecurityHeaders() {
    }

    static Customizer<HeadersConfigurer<HttpSecurity>> customizer() {
        return h -> h
            .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(SWAGGER,
                new ContentSecurityPolicyHeaderWriter(SWAGGER_CSP)))
            .addHeaderWriter(new DelegatingRequestMatcherHeaderWriter(new NegatedRequestMatcher(SWAGGER),
                new ContentSecurityPolicyHeaderWriter(APP_CSP)))
            .httpStrictTransportSecurity(hsts -> hsts.maxAgeInSeconds(HSTS_MAX_AGE_SECONDS).includeSubDomains(false))
            .referrerPolicy(r -> r.policy(ReferrerPolicy.NO_REFERRER))
            .addHeaderWriter(new StaticHeadersWriter("Permissions-Policy", PERMISSIONS_POLICY))
            .crossOriginOpenerPolicy(c -> c.policy(CrossOriginOpenerPolicy.SAME_ORIGIN))
            .crossOriginResourcePolicy(c -> c.policy(CrossOriginResourcePolicy.SAME_ORIGIN));
    }
}
