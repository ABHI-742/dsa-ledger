package com.abhi.dsaledger.idempotency;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.JdbcTemplate;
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
 */
@Component
public class IdempotencyFilter extends OncePerRequestFilter {

    static final String HEADER = "Idempotency-Key";

    private record Stored(String requestHash, Integer status, String contentType, String body) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final MeterRegistry meters;

    public IdempotencyFilter(JdbcTemplate jdbc, ObjectMapper json, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.json = json;
        this.meters = meters;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod()) || request.getHeader(HEADER) == null;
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

        int inserted = jdbc.update("""
            INSERT INTO idempotency_key (user_id, idem_key, method, path, request_hash)
            VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
            """, userId, key, request.getMethod(), request.getRequestURI(), hash);
        if (inserted == 0) {
            replay(userId, key, hash, request, response);
            return;
        }

        ContentCachingResponseWrapper res = new ContentCachingResponseWrapper(response);
        boolean stored = false;
        try {
            chain.doFilter(req, res);
            if (res.getStatus() < 500) {
                jdbc.update("UPDATE idempotency_key SET status = ?, content_type = ?, body = ? WHERE user_id = ? AND idem_key = ?",
                    res.getStatus(), res.getContentType(),
                    new String(res.getContentAsByteArray(), StandardCharsets.UTF_8), userId, key);
                stored = true;
            }
        } finally {
            if (!stored) {
                jdbc.update("DELETE FROM idempotency_key WHERE user_id = ? AND idem_key = ?", userId, key);
            }
            res.copyBodyToResponse();
        }
    }

    private void replay(long userId, String key, String hash, HttpServletRequest request, HttpServletResponse response)
        throws IOException {
        List<Stored> rows = jdbc.query("""
            SELECT request_hash, status, content_type, body FROM idempotency_key WHERE user_id = ? AND idem_key = ?
            """, (rs, i) -> new Stored(rs.getString(1), (Integer) rs.getObject(2), rs.getString(3), rs.getString(4)),
            userId, key);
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
