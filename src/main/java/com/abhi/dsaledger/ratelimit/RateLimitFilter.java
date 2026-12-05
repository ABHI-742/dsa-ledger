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
 * Two rules. Credential endpoints (login, register, refresh) are limited per client IP, which slows down
 * password guessing and account spam. Lecture questions are limited per user, because with an LLM attached
 * each one costs money. Over the limit: 429 with Retry-After, as RFC 9457 problem JSON.
 * Registered in the security chain after bearer-token authentication, so the user is known.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    private final RateLimiter limiter;
    private final ObjectMapper json;
    private final RateLimiter.Limit auth;
    private final RateLimiter.Limit ask;

    public RateLimitFilter(RateLimiter limiter, ObjectMapper json, DsaLedgerProperties.RateLimit config) {
        this.limiter = limiter;
        this.json = json;
        this.auth = new RateLimiter.Limit("auth", config.authPerMinute(), Duration.ofMinutes(1), config.authBurst());
        this.ask = new RateLimiter.Limit("ask", config.askPerMinute(), Duration.ofMinutes(1), config.askBurst());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        RateLimiter.Limit rule = null;
        String client = null;
        if ("POST".equals(request.getMethod())) {
            String path = request.getRequestURI();
            if (path.equals("/api/auth/login") || path.equals("/api/auth/register") || path.equals("/api/auth/refresh")) {
                rule = auth;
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
