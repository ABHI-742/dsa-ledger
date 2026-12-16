package com.abhi.dsaledger.config;

import com.abhi.dsaledger.auth.AccessTokenClaimsValidator;
import com.abhi.dsaledger.auth.TokenService;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.nimbusds.jose.proc.DefaultJOSEObjectTypeVerifier;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import com.abhi.dsaledger.auth.PasswordChangeRequiredFilter;
import com.abhi.dsaledger.auth.SessionVersions;
import com.abhi.dsaledger.auth.TokenVersionValidator;
import java.util.List;


import com.abhi.dsaledger.ratelimit.BadTokenLimit;
import com.abhi.dsaledger.ratelimit.RateLimitFilter;
import org.springframework.security.config.ObjectPostProcessor;
import com.abhi.dsaledger.web.ProblemSecurityHandlers;
import com.abhi.dsaledger.ratelimit.RateLimiter;
import tools.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.JwtTypeValidator;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import com.abhi.dsaledger.user.AppUser;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, RateLimiter limiter, ObjectMapper json,
                                            DsaLedgerProperties props, ProblemSecurityHandlers problems,
                                            SessionVersions sessions)
        throws Exception {
        // Bad tokens are limited per IP around the token check (BadTokenLimit); everything else after it, once the
        // user is known (RateLimitFilter).
        BadTokenLimit badTokens = props.rateLimit().enabled()
            ? new BadTokenLimit(limiter, json, props.rateLimit()) : null;
        if (badTokens != null) {
            http.addFilterBefore(badTokens.gate(), BearerTokenAuthenticationFilter.class);
            http.addFilterAfter(new RateLimitFilter(limiter, json, props.rateLimit()),
                BearerTokenAuthenticationFilter.class);
        }
        http.addFilterAfter(new PasswordChangeRequiredFilter(problems), BearerTokenAuthenticationFilter.class);
        http
            // API calls use bearer tokens, which a browser never attaches by itself, so Spring's CSRF tokens are
            // not needed. The one cookie (the refresh token, sent only to /api/auth) is guarded in RefreshCookie.
            .csrf(csrf -> csrf.disable())
            .headers(SecurityHeaders.customizer())
            // Uses CorsConfig's allow-list; with none configured, no origin gets cross-origin access.
            .cors(org.springframework.security.config.Customizer.withDefaults())
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/", "/index.html", "/app.js", "/style.css", "/favicon.ico").permitAll()
                .requestMatchers("/actuator/health/**", "/actuator/info", "/actuator/prometheus").permitAll()
                .requestMatchers(HttpMethod.GET, "/.well-known/jwks.json").permitAll()
                .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                .requestMatchers("/api/auth/**").permitAll()
                // Unsubscribe links work signed out: the link's own secret is the credential.
                .requestMatchers(HttpMethod.POST, "/api/notifications/unsubscribe").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/problems/**", "/api/topics", "/api/leaderboard",
                    "/api/lectures").permitAll()
                // A first gate: staff roles only. Each admin method then checks its own permission.
                .requestMatchers("/api/admin/**").hasAnyRole(AppUser.Role.staff())
                .anyRequest().authenticated())
            .exceptionHandling(e -> e.authenticationEntryPoint(problems.entryPoint())
                .accessDeniedHandler(problems.accessDeniedHandler()))
            .oauth2ResourceServer(o -> o
                .jwt(jwt -> jwt.jwtAuthenticationConverter(jwtAuthenticationConverter(sessions)))
                .authenticationEntryPoint(problems.entryPoint())
                .accessDeniedHandler(problems.accessDeniedHandler())
                .withObjectPostProcessor(new ObjectPostProcessor<BearerTokenAuthenticationFilter>() {
                    @Override
                    public <O extends BearerTokenAuthenticationFilter> O postProcess(O filter) {
                        if (badTokens != null) {
                            filter.setAuthenticationFailureHandler(badTokens.failureHandler(problems.entryPoint()));
                        }
                        return filter;
                    }
                }));
        return http.build();
    }

    /**
     * Authorities come from the user's role in the database (read while validating the token), not from the
     * token's role claim, so a demoted admin loses admin rights on the next request. A role grants
     * {@code ROLE_<name>} and one authority per permission (see {@link AppUser.Role}).
     */
    private JwtAuthenticationConverter jwtAuthenticationConverter(SessionVersions sessions) {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> {
            String role = TokenVersionValidator.currentRole(jwt, sessions);
            return AppUser.Role.parse(role).map(AppUser.Role::authorities).orElse(List.of());
        });
        return converter;
    }

    @Bean
    JwtKeys jwtKeys(DsaLedgerProperties props) {
        return JwtKeys.load(props.jwt());
    }

    /** Signs with the active key only, so the encoder never has to choose. */
    @Bean
    JwtEncoder jwtEncoder(JwtKeys keys) {
        return new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(keys.active())));
    }

    @Bean
    JwtDecoder jwtDecoder(JwtKeys keys, DsaLedgerProperties props, SessionVersions versions) {
        NimbusJwtDecoder decoder = new NimbusJwtDecoder(jwtProcessor(keys));
        String audience = props.jwt().audience();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
            // exp and nbf (60 s skew), iss, and typ at+jwt. Spring's default set insists on typ JWT instead.
            new JwtTimestampValidator(), new JwtIssuerValidator(props.jwt().issuer()),
            new JwtTypeValidator(TokenService.TOKEN_TYPE),
            new JwtClaimValidator<List<String>>(JwtClaimNames.AUD, aud -> aud != null && aud.contains(audience)),
            new AccessTokenClaimsValidator(props.jwt().ttl()),
            new TokenVersionValidator(versions)));
        return decoder;
    }

    /**
     * Signature checking: the key is picked by the token's {@code kid} among the configured keys, the algorithm
     * must be one those keys use (so {@code alg: none} and HMAC-with-the-public-key tricks fail), and the header
     * type must be {@code at+jwt}. Claims are left to the Spring validators above.
     */
    public static DefaultJWTProcessor<SecurityContext> jwtProcessor(JwtKeys keys) {
        DefaultJWTProcessor<SecurityContext> processor = new DefaultJWTProcessor<>();
        processor.setJWSKeySelector(new JWSVerificationKeySelector<>(keys.algorithms(),
            new ImmutableJWKSet<>(keys.publicSet())));
        processor.setJWSTypeVerifier(new DefaultJOSEObjectTypeVerifier<>(new JOSEObjectType(TokenService.TOKEN_TYPE)));
        processor.setJWTClaimsSetVerifier((claims, context) -> { });
        return processor;
    }
}
