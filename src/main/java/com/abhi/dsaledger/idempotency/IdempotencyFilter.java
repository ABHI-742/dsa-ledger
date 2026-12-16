package com.abhi.dsaledger.idempotency;

import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

import tools.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

/**
 * Idempotency-Key for POST requests (the IETF httpapi draft's semantics). A client that retries after a
 * timeout sends the same key; the first request runs, and repeats get the stored status and body back
 * (with {@code Idempotent-Replayed: true}) instead of creating a second lecture or cohort.
 * Keys are scoped per user and kept 24 hours ({@link IdempotencyPurge}). The same key with a different body is a 422; a repeat while
 * the first is still running is a 409. 5xx responses are not stored, so the client can retry those.
 *
 * <p>Runs after the security chain (it needs the user), as an ordinary servlet filter.
 *
 * <p>Responses that carry credentials (new access or refresh tokens, a session cookie) are never stored: the
 * table would hold live tokens in plain text, and replaying an already-rotated refresh token would end the
 * session as token reuse. Those routes are skipped, and any other response with a token in it releases the key.
 * A key whose first request never finished (its replica died) is taken over after {@link #ABANDONED}.
 */
@Component
public class IdempotencyFilter extends OncePerRequestFilter {

    static final String HEADER = "Idempotency-Key";

    /** How long a key may stay "in progress" before a retry may take it over. */
    static final java.time.Duration ABANDONED = java.time.Duration.ofMinutes(2);

    /** Routes whose responses carry credentials. */
    private static final List<String> CREDENTIAL_ROUTES = List.of("/api/auth/", "/api/me/password");

    private record Stored(String requestHash, Integer status, String contentType, String body, String headers) {
    }

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final MeterRegistry meters;

    public IdempotencyFilter(JdbcClient jdbc, ObjectMapper json, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.json = json;
        this.meters = meters;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (!"POST".equals(request.getMethod()) || request.getHeader(HEADER) == null) {
            return true;
        }
        String path = request.getRequestURI();
        return CREDENTIAL_ROUTES.stream().anyMatch(path::startsWith);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (!(auth instanceof JwtAuthenticationToken jwt)) {
            chain.doFilter(request, response); // anonymous calls (login, register) have no scope for a key
            return;
        }
        String key = request.getHeader(HEADER).trim();
        if (key.isEmpty() || key.length() > 100) {
            problem(request, response, HttpStatus.BAD_REQUEST, HEADER + " must be 1-100 characters");
            return;
        }
        long userId = Long.parseLong(jwt.getToken().getSubject());
        CachedBodyRequest req = new CachedBodyRequest(request);
        String hash = fingerprint(request.getMethod(), request.getRequestURI(), req.body());

        int inserted = jdbc.sql("""
            INSERT INTO idempotency_key (user_id, idem_key, method, path, request_hash)
            VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
            """).param(userId).param(key).param(request.getMethod()).param(request.getRequestURI()).param(hash).update();
        if (inserted == 0 && takeOver(userId, key, hash) == 0) {
            replay(userId, key, hash, request, response);
            return;
        }

        ContentCachingResponseWrapper res = new ContentCachingResponseWrapper(response);
        boolean stored = false;
        try {
            chain.doFilter(req, res);
            if (res.getStatus() < 500 && !carriesCredentials(res)) {
                jdbc.sql("""
                    UPDATE idempotency_key SET status = ?, content_type = ?, body = ?, headers = ?
                    WHERE user_id = ? AND idem_key = ?
                    """).param(res.getStatus()).param(res.getContentType()).param(new String(res.getContentAsByteArray(), StandardCharsets.UTF_8)).param(replayedHeaders(res)).param(userId).param(key).update();
                stored = true;
            }
        } finally {
            if (!stored) {
                jdbc.sql("DELETE FROM idempotency_key WHERE user_id = ? AND idem_key = ?").param(userId)
                    .param(key).update();
            }
            res.copyBodyToResponse();
        }
    }

    /** Response headers a repeat must see again; never Set-Cookie or anything request-specific. */
    static final java.util.Set<String> REPLAYED_HEADERS = java.util.Set.of("Location", "Retry-After", "ETag");

    private static @Nullable String replayedHeaders(HttpServletResponse res) {
        StringBuilder out = new StringBuilder();
        for (String name : REPLAYED_HEADERS) {
            String value = res.getHeader(name);
            if (value != null && value.indexOf('\n') < 0 && value.indexOf('\r') < 0) {
                out.append(name).append(": ").append(value).append('\n');
            }
        }
        return out.isEmpty() ? null : out.toString();
    }

    /** Claims a key whose first request (same body) has been "in progress" longer than {@link #ABANDONED}. */
    private int takeOver(long userId, String key, String hash) {
        int taken = jdbc.sql("""
            UPDATE idempotency_key SET created_at = now()
            WHERE user_id = ? AND idem_key = ? AND request_hash = ? AND status IS NULL
              AND created_at < now() - make_interval(secs => ?)
            """).param(userId).param(key).param(hash).param(ABANDONED.toSeconds()).update();
        if (taken > 0) {
            meters.counter("dsaledger.idempotency", "outcome", "taken_over").increment();
        }
        return taken;
    }

    private static boolean carriesCredentials(ContentCachingResponseWrapper res) {
        if (res.getHeader("Set-Cookie") != null) {
            return true;
        }
        String body = new String(res.getContentAsByteArray(), StandardCharsets.UTF_8);
        return body.contains("\"refreshToken\"") || body.contains("\"accessToken\"");
    }

    private void replay(long userId, String key, String hash, HttpServletRequest request, HttpServletResponse response)
        throws IOException {
        List<Stored> rows = jdbc.sql("""
            SELECT request_hash, status, content_type, body, headers FROM idempotency_key
            WHERE user_id = ? AND idem_key = ?
            """).param(userId).param(key).query((rs, i) -> new Stored(rs.getString(1), (Integer) rs.getObject(2), rs.getString(3), rs.getString(4),
                rs.getString(5))).list();
        if (rows.isEmpty()) { // the first request failed with a 5xx and released the key just now
            problem(request, response, HttpStatus.CONFLICT, "a request with this " + HEADER + " just failed; retry");
            return;
        }
        Stored s = rows.get(0);
        if (!s.requestHash().equals(hash)) {
            meters.counter("dsaledger.idempotency", "outcome", "mismatch").increment();
            problem(request, response, HttpStatus.UNPROCESSABLE_ENTITY,
                HEADER + " was already used for a different request");
        } else if (s.status() == null) {
            meters.counter("dsaledger.idempotency", "outcome", "in_progress").increment();
            problem(request, response, HttpStatus.CONFLICT, "a request with this " + HEADER + " is still running");
        } else {
            meters.counter("dsaledger.idempotency", "outcome", "replayed").increment();
            response.setStatus(s.status());
            response.setHeader("Idempotent-Replayed", "true");
            if (s.headers() != null) {
                s.headers().lines().forEach(line -> {
                    int colon = line.indexOf(": ");
                    if (colon > 0 && REPLAYED_HEADERS.contains(line.substring(0, colon))) {
                        response.setHeader(line.substring(0, colon), line.substring(colon + 2));
                    }
                });
            }
            if (s.contentType() != null) {
                response.setContentType(s.contentType());
            }
            if (s.body() != null) {
                response.getOutputStream().write(s.body().getBytes(StandardCharsets.UTF_8));
            }
        }
    }

    private void problem(HttpServletRequest request, HttpServletResponse response, HttpStatus status, String detail)
        throws IOException {
        ProblemDetail p = ProblemDetail.forStatusAndDetail(status, detail);
        p.setInstance(URI.create(request.getRequestURI()));
        p.setProperty("requestId", org.slf4j.MDC.get("requestId"));
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        json.writeValue(response.getOutputStream(), p);
    }

    static String fingerprint(String method, String path, byte[] body) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update((method + " " + path + "\n").getBytes(StandardCharsets.UTF_8));
            sha.update(body);
            return HexFormat.of().formatHex(sha.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
