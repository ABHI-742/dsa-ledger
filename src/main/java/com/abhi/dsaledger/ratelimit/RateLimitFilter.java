package com.abhi.dsaledger.ratelimit;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.server.PathContainer;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * Picks at most one rule per request, in this order, and answers 429 with Retry-After (RFC 9457 problem JSON)
 * when it is used up:
 * <ol>
 *   <li><b>Routes</b> from {@code dsaledger.rate-limit.routes}: a name, a method (or {@code *}), a path pattern,
 *       whether to count per user or per IP, and the limit. The first match wins, so a route can tighten or loosen
 *       any endpoint, reads included.</li>
 *   <li><b>auth</b>: endpoints that check a password or a secret token, per client IP (password guessing, account
 *       spam).</li>
 *   <li><b>refresh</b>: per IP, in its own larger bucket, since the web page refreshes on every load.</li>
 *   <li><b>ask</b>: lecture questions, per user, because with an LLM attached each one costs money.</li>
 *   <li><b>write</b>: every other POST, PUT, PATCH or DELETE under {@code /api}, per user (per IP when signed
 *       out), so no write endpoint is unlimited.</li>
 * </ol>
 * Reads are not limited unless a route says so. The client IP is the connection's address, or the
 * {@code X-Forwarded-For} address when the connection comes from a trusted proxy ({@code TRUSTED_PROXIES}).
 * Registered after bearer-token authentication, so the user is known.
 */
public class RateLimitFilter extends OncePerRequestFilter {

    /** Endpoints that check a password or a secret token: limited per client IP. */
    static final Set<String> AUTH_PATHS = Set.of("/api/auth/login", "/api/auth/register",
        "/api/auth/password-reset", "/api/auth/password-reset/confirm",
        "/api/auth/email/verify", "/api/auth/email/revert", "/api/me/password", "/api/me/email", "/api/notifications/unsubscribe");

    private static final Set<String> WRITES = Set.of("POST", "PUT", "PATCH", "DELETE");

    private record Route(RateLimiter.Limit limit, String method, PathPattern pattern, boolean perUser) {
    }

    private final RateLimiter limiter;
    private final ObjectMapper json;
    private final List<Route> routes;
    private final RateLimiter.Limit auth;
    private final RateLimiter.Limit refresh;
    private final RateLimiter.Limit ask;
    private final RateLimiter.Limit write;

    public RateLimitFilter(RateLimiter limiter, ObjectMapper json, DsaLedgerProperties.RateLimit config) {
        this.limiter = limiter;
        this.json = json;
        this.auth = perMinute("auth", config.authPerMinute(), config.authBurst());
        this.refresh = perMinute("refresh", config.refreshPerMinute(), config.refreshBurst());
        this.ask = perMinute("ask", config.askPerMinute(), config.askBurst());
        this.write = perMinute("write", config.writePerMinute(), config.writeBurst());
        this.routes = config.routesEnabled() ? routes(config.routes()) : List.of();
    }

    private static RateLimiter.Limit perMinute(String name, int perMinute, int burst) {
        return new RateLimiter.Limit(name, perMinute, Duration.ofMinutes(1), burst);
    }

    private static List<Route> routes(List<DsaLedgerProperties.RateLimit.Route> configured) {
        if (configured == null) {
            return List.of();
        }
        PathPatternParser parser = new PathPatternParser();
        return configured.stream().map(r -> {
            if (r.name() == null || r.name().isBlank() || r.path() == null || r.perMinute() <= 0) {
                throw new IllegalStateException("dsaledger.rate-limit.routes: each route needs a name, a path and "
                    + "per-minute > 0, got " + r);
            }
            String key = r.key() == null ? "user" : r.key().toLowerCase(Locale.ROOT);
            if (!key.equals("user") && !key.equals("ip")) {
                throw new IllegalStateException("rate-limit route '" + r.name() + "': key must be user or ip");
            }
            String method = r.method() == null || r.method().isBlank() ? "*" : r.method().toUpperCase(Locale.ROOT);
            int burst = r.burst() > 0 ? r.burst() : r.perMinute();
            return new Route(perMinute(r.name(), r.perMinute(), burst), method, parser.parse(r.path()),
                key.equals("user"));
        }).toList();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        String method = request.getMethod();
        String path = request.getRequestURI();
        RateLimiter.Limit rule = null;
        String client = null;

        for (Route r : routes) {
            if ((r.method().equals("*") || r.method().equals(method))
                && r.pattern().matches(PathContainer.parsePath(path))) {
                rule = r.limit();
                client = r.perUser() ? userOrIp(request) : ip(request);
                break;
            }
        }
        if (rule == null && WRITES.contains(method)) {
            if (AUTH_PATHS.contains(path)) {
                rule = auth;
                client = ip(request);
            } else if (path.equals("/api/auth/refresh")) {
                rule = refresh;
                client = ip(request);
            } else if (path.equals("/api/lectures/ask")) {
                rule = ask;
                client = userOrIp(request);
            } else if (path.startsWith("/api/")) {
                rule = write;
                client = userOrIp(request);
            }
        }

        if (rule != null) {
            RateLimiter.Result r = limiter.check(rule, client);
            if (!r.allowed()) {
                reject(request, response, json, rule, r.retryAfterMillis());
                return;
            }
        }
        chain.doFilter(request, response);
    }

    /** Answers 429 with Retry-After and RFC 9457 problem JSON naming the rule. */
    static void reject(HttpServletRequest request, HttpServletResponse response, ObjectMapper json,
                       RateLimiter.Limit rule, long retryAfterMillis) throws IOException {
        long seconds = Math.max(1, (retryAfterMillis + 999) / 1000);
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.TOO_MANY_REQUESTS,
            "rate limit '" + rule.name() + "' exceeded; retry in " + seconds + " s");
        problem.setTitle("Too Many Requests");
        problem.setInstance(URI.create(request.getRequestURI()));
        problem.setProperty("requestId", org.slf4j.MDC.get("requestId"));
        response.setStatus(429);
        response.setHeader("Retry-After", String.valueOf(seconds));
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        json.writeValue(response.getOutputStream(), problem);
    }

    static String ip(HttpServletRequest request) {
        return "ip:" + request.getRemoteAddr();
    }

    private static String userOrIp(HttpServletRequest request) {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        return a instanceof JwtAuthenticationToken jwt ? "user:" + jwt.getToken().getSubject() : ip(request);
    }
}
