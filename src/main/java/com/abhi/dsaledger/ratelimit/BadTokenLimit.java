package com.abhi.dsaledger.ratelimit;

import java.io.IOException;
import java.time.Duration;
import java.util.Locale;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * A per-IP limit on rejected access tokens. {@link RateLimitFilter} runs after the token check so it can count per
 * user, which means a request with a bad token is answered 401 before any limit applies. Without this, one client
 * could send forged or expired tokens without end, each costing a signature check.
 *
 * <p>Two parts, because a token's validity is only known after checking it:
 * <ul>
 *   <li>{@link #gate()} runs before the token check. If the client IP has used up its allowance of bad tokens,
 *       any request carrying a bearer token gets 429 without being checked. Requests without a token (login,
 *       refresh, public reads) pass, so a client that was locked out can still sign in again.</li>
 *   <li>{@link #failureHandler} replaces the bearer filter's failure handler: each rejected token takes one cell
 *       from the IP's allowance, and the one that uses it up is answered 429 instead of 401.</li>
 * </ul>
 * Only tokens the server rejected count ({@link InvalidBearerTokenException}: bad signature, expired, wrong
 * claims, ended session). A server-side failure ({@link AuthenticationServiceException}, for example the
 * database being down) is not the client's fault and is passed on as before.
 *
 * <p>Trade-off: while an IP is locked out, valid tokens from it are refused too, since checking them is the work
 * being saved. The default allowance (30 a minute, 20 back to back) is far above what a page does when its token
 * expires (one 401, then a refresh).
 */
public class BadTokenLimit {

    private static final String BEARER = "bearer ";

    private final RateLimiter limiter;
    private final ObjectMapper json;
    private final RateLimiter.Limit limit;

    public BadTokenLimit(RateLimiter limiter, ObjectMapper json, DsaLedgerProperties.RateLimit config) {
        this.limiter = limiter;
        this.json = json;
        this.limit = new RateLimiter.Limit("bad-token", config.badTokenPerMinute(), Duration.ofMinutes(1),
            config.badTokenBurst());
    }

    /** Refuses requests with a bearer token from an IP that has sent too many bad ones, before checking them. */
    public OncePerRequestFilter gate() {
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                            FilterChain chain) throws ServletException, IOException {
                if (hasBearerToken(request)) {
                    RateLimiter.Result r = limiter.peek(limit, RateLimitFilter.ip(request));
                    if (!r.allowed()) {
                        limiter.recordDecision(limit, false);
                        RateLimitFilter.reject(request, response, json, limit, r.retryAfterMillis());
                        return;
                    }
                }
                chain.doFilter(request, response);
            }
        };
    }

    /** Charges each rejected token to the client IP, then answers as {@code entryPoint} would (or 429). */
    public AuthenticationFailureHandler failureHandler(AuthenticationEntryPoint entryPoint) {
        return (request, response, exception) -> {
            if (exception instanceof AuthenticationServiceException) {
                throw exception; // the server failed, not the token; same as Spring's default handler
            }
            if (exception instanceof InvalidBearerTokenException) {
                RateLimiter.Result r = limiter.check(limit, RateLimitFilter.ip(request));
                if (!r.allowed()) {
                    RateLimitFilter.reject(request, response, json, limit, r.retryAfterMillis());
                    return;
                }
            }
            entryPoint.commence(request, response, exception);
        };
    }

    static boolean hasBearerToken(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        return header != null && header.length() > BEARER.length()
            && header.substring(0, BEARER.length()).toLowerCase(Locale.ROOT).equals(BEARER);
    }
}
