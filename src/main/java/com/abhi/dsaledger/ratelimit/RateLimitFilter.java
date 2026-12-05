package com.abhi.dsaledger.ratelimit;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Three rules. Credential endpoints (login, register, password and email changes) are limited per client IP,
 * which slows down password guessing and account spam. Refresh is limited per IP too, in its own bucket with
 * a larger allowance, since the web page refreshes on every load and in every tab. Lecture questions are limited per user, because with an LLM attached
 * each one costs money. Over the limit: 429 with Retry-After, as RFC 9457 problem JSON.
 * Registered in the security chain after bearer-token authentication, so the user is known.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimiter limiter;
    private final ObjectMapper json;
    /** Endpoints that check a password or a secret token: limited per client IP. */
    static final java.util.Set<String> AUTH_PATHS = java.util.Set.of("/api/auth/login", "/api/auth/register",
        "/api/auth/password-reset", "/api/auth/password-reset/confirm",
        "/api/auth/email/verify", "/api/me/password", "/api/me/email");

    private final RateLimiter.Limit auth;
    private final RateLimiter.Limit refresh;
    private final RateLimiter.Limit ask;

    public RateLimitFilter(RateLimiter limiter, ObjectMapper json, DsaLedgerProperties.RateLimit config) {
        this.limiter = limiter;
        this.json = json;
        this.auth = new RateLimiter.Limit("auth", config.authPerMinute(), Duration.ofMinutes(1), config.authBurst());
        this.refresh = new RateLimiter.Limit("refresh", config.refreshPerMinute(), Duration.ofMinutes(1),
            config.refreshBurst());
        this.ask = new RateLimiter.Limit("ask", config.askPerMinute(), Duration.ofMinutes(1), config.askBurst());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        RateLimiter.Limit rule = null;
        String client = null;
        if ("POST".equals(request.getMethod()) || "PUT".equals(request.getMethod())) {
            String path = request.getRequestURI();
            if (AUTH_PATHS.contains(path)) {
                rule = auth;
                client = "ip:" + request.getRemoteAddr();
            } else if (path.equals("/api/auth/refresh")) {
                rule = refresh;
                client = "ip:" + request.getRemoteAddr();
            } else if (path.equals("/api/lectures/ask")) {
                rule = ask;
                Authentication a = SecurityContextHolder.getContext().getAuthentication();
                client = a instanceof JwtAuthenticationToken jwt ? "user:" + jwt.getToken().getSubject()
                    : "ip:" + request.getRemoteAddr();
            }
        }
        if (rule != null) {
            RateLimiter.Result r = limiter.check(rule, client);
            if (!r.allowed()) {
                long seconds = Math.max(1, (r.retryAfterMillis() + 999) / 1000);
                ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS,
                    "rate limit '" + rule.name() + "' exceeded; retry in " + seconds + " s");
                problem.setTitle("Too Many Requests");
                problem.setInstance(URI.create(request.getRequestURI()));
                problem.setProperty("requestId", org.slf4j.MDC.get("requestId"));
                response.setStatus(429);
                response.setHeader("Retry-After", String.valueOf(seconds));
                response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
                json.writeValue(response.getOutputStream(), problem);
                return;
            }
        }
        chain.doFilter(request, response);
    }
}
