package com.abhi.dsaledger.auth;

import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.config.SessionProperties;
import com.abhi.dsaledger.web.ApiException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * The refresh token as an httpOnly cookie, for browsers. Script on the page (including injected script) cannot
 * read it, so an XSS bug can no longer steal a session that outlives the page.
 *
 * <p>A client opts in by sending {@code X-Token-Transport: cookie}. Then login, register, refresh and password
 * change put the refresh token in the cookie and leave it out of the JSON. Other clients (mobile, CLI, scripts)
 * keep getting it in the JSON and sending it in the body, as before.
 *
 * <p>The cookie is {@code HttpOnly}, {@code Secure}, {@code SameSite=Strict} and scoped to {@code /api/auth}, so
 * it is sent nowhere but refresh and logout. A cookie brings back CSRF, so using it also requires:
 * <ul>
 *   <li>the {@code X-Token-Transport: cookie} header. A cross-site page cannot add a custom header without a CORS
 *       preflight, and this server answers no preflight, so forms and simple requests from other sites fail;</li>
 *   <li>an {@code Origin}, if sent, of this server (or {@code account.app-base-url}), and no
 *       {@code Sec-Fetch-Site: cross-site}.</li>
 * </ul>
 * {@code SameSite=Strict} alone already keeps the cookie off cross-site requests in current browsers; the checks
 * cover older ones and same-site subdomains.
 */
@Component
public class RefreshCookie {

    public static final String NAME = "dsaledger_refresh";
    public static final String TRANSPORT_HEADER = "X-Token-Transport";
    static final String PATH = "/api/auth";

    private final boolean secure;
    private final @Nullable String appOrigin;

    public RefreshCookie(SessionProperties session, DsaLedgerProperties props) {
        this.secure = session.cookieSecure();
        this.appOrigin = props.account() == null ? null : origin(props.account().appBaseUrl());
    }

    /** Whether this client asked for the refresh token as a cookie. */
    public boolean wanted(HttpServletRequest request) {
        return "cookie".equalsIgnoreCase(request.getHeader(TRANSPORT_HEADER));
    }

    /**
     * Hands a new session's tokens to the client: for a cookie client, sets the cookie and returns the response
     * without the refresh token; otherwise returns it unchanged.
     */
    public AuthController.TokenResponse deliver(AuthController.TokenResponse tokens, HttpServletRequest request,
                                                HttpServletResponse response) {
        if (!wanted(request)) {
            return tokens;
        }
        Duration maxAge = Duration.between(Instant.now(), tokens.refreshTokenExpiresAt());
        response.addHeader(HttpHeaders.SET_COOKIE,
            cookie(java.util.Objects.requireNonNull(tokens.refreshToken()), maxAge).toString());
        return tokens.withoutRefreshToken();
    }

    /**
     * The refresh token to use: from the JSON body if given (a token in the body cannot be forged by another
     * site), else from the cookie, after the CSRF checks. Empty when there is neither.
     */
    public Optional<String> resolve(@Nullable String fromBody, HttpServletRequest request) {
        if (fromBody != null && !fromBody.isBlank()) {
            return Optional.of(fromBody);
        }
        String fromCookie = read(request);
        if (fromCookie == null) {
            return Optional.empty();
        }
        if (!wanted(request) || crossSite(request)) {
            throw new ApiException(HttpStatus.FORBIDDEN, "cross-site request refused");
        }
        return Optional.of(fromCookie);
    }

    /** Removes the cookie (logout, or a refresh token that no longer works). */
    public void clear(HttpServletResponse response) {
        response.addHeader(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO).toString());
    }

    private ResponseCookie cookie(String value, Duration maxAge) {
        return ResponseCookie.from(NAME, value).httpOnly(true).secure(secure).sameSite("Strict").path(PATH)
            .maxAge(maxAge.isNegative() ? Duration.ZERO : maxAge).build();
    }

    private static @Nullable String read(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie c : cookies) {
            if (NAME.equals(c.getName()) && c.getValue() != null && !c.getValue().isBlank()) {
                return c.getValue();
            }
        }
        return null;
    }

    private boolean crossSite(HttpServletRequest request) {
        if ("cross-site".equalsIgnoreCase(request.getHeader("Sec-Fetch-Site"))) {
            return true;
        }
        String origin = request.getHeader(HttpHeaders.ORIGIN);
        if (origin == null) {
            return false; // same-origin GETs and non-browser clients send none; the header check still applies
        }
        String own = request.getScheme() + "://" + request.getServerName() + ":" + request.getServerPort();
        String given = origin(origin);
        return given == null || !(given.equals(origin(own)) || given.equals(appOrigin));
    }

    /** scheme://host:port, lower case, with the default port filled in; null if it is not an http(s) URL. */
    static @Nullable String origin(@Nullable String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        try {
            URI u = URI.create(url.trim());
            String scheme = u.getScheme() == null ? null : u.getScheme().toLowerCase(Locale.ROOT);
            if (u.getHost() == null || !("http".equals(scheme) || "https".equals(scheme))) {
                return null;
            }
            int port = u.getPort() != -1 ? u.getPort() : "https".equals(scheme) ? 443 : 80;
            return scheme + "://" + u.getHost().toLowerCase(Locale.ROOT) + ":" + port;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
