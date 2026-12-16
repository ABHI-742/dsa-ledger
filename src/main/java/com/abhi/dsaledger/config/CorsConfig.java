package com.abhi.dsaledger.config;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * CORS for a frontend served from another origin, such as a separate SPA. Off until origins are listed.
 *
 * <ul>
 *   <li>Only the exact origins listed may call the API; no wildcard. A request from any other origin, or a
 *       preflight asking for anything not allowed below, gets 403.</li>
 *   <li>Credentials are not allowed: a cross-origin frontend authenticates with the bearer token and sends its
 *       refresh token in the body. Browsers then never attach the refresh cookie to cross-origin calls.</li>
 *   <li>{@code X-Token-Transport} is not an allowed header, so the cookie flow stays same-origin only. Its CSRF
 *       defence ({@link com.abhi.dsaledger.auth.RefreshCookie}) depends on that preflight never succeeding.</li>
 *   <li>The responses a client needs to read are exposed: {@code Retry-After} on 429, {@code X-Request-Id},
 *       {@code Idempotent-Replayed}, {@code Location}.</li>
 * </ul>
 */
@Configuration
public class CorsConfig {

    /**
     * @param allowedOrigins exact origins ({@code https://app.example.com}, scheme, host and optional port; no path,
     *                       no wildcard). Empty: no cross-origin access at all.
     * @param maxAge         how long a browser may cache a preflight answer
     */
    @ConfigurationProperties("dsaledger.cors")
    public record Properties(@DefaultValue({}) List<String> allowedOrigins, @DefaultValue("PT1H") Duration maxAge) {
        public Properties {
            allowedOrigins = allowedOrigins.stream().map(String::trim).filter(o -> !o.isEmpty())
                .map(Properties::checkOrigin).toList();
        }

        static String checkOrigin(String origin) {
            URI u;
            try {
                u = URI.create(origin);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("dsaledger.cors.allowed-origins: not a URL: " + origin);
            }
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            boolean bare = (u.getPath() == null || u.getPath().isEmpty()) && u.getQuery() == null
                && u.getFragment() == null && u.getUserInfo() == null;
            if (!(scheme.equals("https") || scheme.equals("http")) || u.getHost() == null || !bare
                || origin.contains("*")) {
                throw new IllegalStateException("dsaledger.cors.allowed-origins: give an origin such as "
                    + "https://app.example.com (scheme, host, optional port; no path or wildcard): " + origin);
            }
            return origin.toLowerCase(Locale.ROOT);
        }
    }

    static final List<String> ALLOWED_HEADERS = List.of("Authorization", "Content-Type", "Idempotency-Key",
        "X-Request-Id", "API-Version");
    static final List<String> EXPOSED_HEADERS = List.of("Retry-After", "X-Request-Id", "Idempotent-Replayed",
        "Location");

    @Bean
    CorsConfigurationSource corsConfigurationSource(Properties props) {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        if (props.allowedOrigins().isEmpty()) {
            return source; // nothing registered: no CORS headers, cross-origin calls stay blocked by the browser
        }
        CorsConfiguration api = new CorsConfiguration();
        api.setAllowedOrigins(props.allowedOrigins());
        api.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE"));
        api.setAllowedHeaders(ALLOWED_HEADERS);
        api.setExposedHeaders(EXPOSED_HEADERS);
        api.setAllowCredentials(false);
        api.setMaxAge(props.maxAge());
        source.registerCorsConfiguration("/api/**", api);

        CorsConfiguration jwks = new CorsConfiguration();
        jwks.setAllowedOrigins(props.allowedOrigins());
        jwks.setAllowedMethods(List.of("GET"));
        jwks.setMaxAge(props.maxAge());
        source.registerCorsConfiguration("/.well-known/jwks.json", jwks);
        return source;
    }
}
