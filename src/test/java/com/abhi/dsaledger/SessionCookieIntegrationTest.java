package com.abhi.dsaledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import com.abhi.dsaledger.auth.RefreshCookie;
import tools.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** The absolute session limit, and the browser's refresh token as an httpOnly cookie with its CSRF checks. */
class SessionCookieIntegrationTest extends IntegrationTestBase {

    private static final String PW = "quiet-river-stone-42";

    @Autowired
    JdbcTemplate jdbc;

    private String register() throws Exception {
        String user = "ck-" + UUID.randomUUID().toString().substring(0, 8);
        mvc.perform(jsonBody(post("/api/auth/register"), Map.of("username", user, "password", PW)))
            .andExpect(status().isCreated());
        return user;
    }

    private static MockHttpServletRequestBuilder browser(MockHttpServletRequestBuilder b) {
        return b.header(RefreshCookie.TRANSPORT_HEADER, "cookie");
    }

    private MockHttpServletResponse cookieLogin(String user) throws Exception {
        return mvc.perform(jsonBody(browser(post("/api/auth/login")), Map.of("username", user, "password", PW)))
            .andExpect(status().isOk()).andReturn().getResponse();
    }

    private static String setCookie(MockHttpServletResponse r) {
        return r.getHeaders(HttpHeaders.SET_COOKIE).stream().filter(h -> h.startsWith(RefreshCookie.NAME + "="))
            .findFirst().orElse(null);
    }

    private static Cookie cookieOf(MockHttpServletResponse r) {
        String h = setCookie(r);
        return new Cookie(RefreshCookie.NAME, h.substring(h.indexOf('=') + 1, h.indexOf(';')));
    }

    private MockHttpServletResponse cookieRefresh(Cookie c) throws Exception {
        return mvc.perform(browser(post("/api/auth/refresh")).cookie(c)).andReturn().getResponse();
    }

    @Test
    void aBrowserGetsTheRefreshTokenOnlyAsAHardenedCookie() throws Exception {
        String user = register();
        MockHttpServletResponse login = cookieLogin(user);
        JsonNode body = json.readTree(login.getContentAsString());
        assertThat(body.has("refreshToken")).as("not readable by page script").isFalse();
        assertThat(body.get("token").asString()).isNotBlank();
        assertThat(setCookie(login)).contains("HttpOnly").contains("Secure").contains("SameSite=Strict")
            .contains("Path=/api/auth").containsPattern("Max-Age=\\d{6,}");

        // Refresh from the cookie: a new access token and a new cookie; the old cookie is now used.
        Cookie first = cookieOf(login);
        MockHttpServletResponse refreshed = cookieRefresh(first);
        assertThat(refreshed.getStatus()).isEqualTo(200);
        JsonNode next = json.readTree(refreshed.getContentAsString());
        assertThat(next.has("refreshToken")).isFalse();
        mvc.perform(auth(get("/api/me"), next.get("token").asString())).andExpect(status().isOk());
        Cookie second = cookieOf(refreshed);
        assertThat(second.getValue()).isNotEqualTo(first.getValue());

        // Replaying the used cookie is reuse: refused, the cookie is cleared, and the session is gone.
        MockHttpServletResponse replay = cookieRefresh(first);
        assertThat(replay.getStatus()).isEqualTo(401);
        assertThat(setCookie(replay)).contains("Max-Age=0");
        assertThat(cookieRefresh(second).getStatus()).isEqualTo(401);
    }

    @Test
    void theCookieIsRefusedWithoutTheHeaderOrFromAnotherSite() throws Exception {
        Cookie c = cookieOf(cookieLogin(register()));
        // A form or simple request from another site carries the cookie but cannot add the header.
        mvc.perform(post("/api/auth/refresh").cookie(c)).andExpect(status().isForbidden());
        mvc.perform(browser(post("/api/auth/refresh")).cookie(c).header("Origin", "https://evil.example"))
            .andExpect(status().isForbidden());
        mvc.perform(browser(post("/api/auth/refresh")).cookie(c).header("Origin", "null"))
            .andExpect(status().isForbidden());
        mvc.perform(browser(post("/api/auth/refresh")).cookie(c).header("Sec-Fetch-Site", "cross-site"))
            .andExpect(status().isForbidden());
        mvc.perform(browser(post("/api/auth/logout")).cookie(c).header("Origin", "https://evil.example"))
            .andExpect(status().isForbidden());
        // None of that used up the token: the page itself (same origin) can still refresh.
        mvc.perform(browser(post("/api/auth/refresh")).cookie(c).header("Origin", "http://localhost")
            .header("Sec-Fetch-Site", "same-origin")).andExpect(status().isOk());
    }

    @Test
    void logoutWithTheCookieEndsTheSessionAndRemovesTheCookie() throws Exception {
        MockHttpServletResponse login = cookieLogin(register());
        String access = json.readTree(login.getContentAsString()).get("token").asString();
        Cookie c = cookieOf(login);
        MockHttpServletResponse out = mvc.perform(browser(post("/api/auth/logout")).cookie(c))
            .andExpect(status().isNoContent()).andReturn().getResponse();
        assertThat(setCookie(out)).contains("Max-Age=0");
        mvc.perform(auth(get("/api/me"), access)).andExpect(status().isUnauthorized());
        assertThat(cookieRefresh(c).getStatus()).isEqualTo(401);
        // Without any token there is nothing to refresh.
        mvc.perform(browser(post("/api/auth/refresh"))).andExpect(status().isUnauthorized());
    }

    @Test
    void aPasswordChangeHandsTheBrowserItsNewSessionAsACookie() throws Exception {
        String user = register();
        MockHttpServletResponse login = cookieLogin(user);
        String access = json.readTree(login.getContentAsString()).get("token").asString();
        MockHttpServletResponse changed = mvc.perform(jsonBody(browser(auth(post("/api/me/password"), access)),
                Map.of("currentPassword", PW, "newPassword", "amber-forest-lamp-77")))
            .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(json.readTree(changed.getContentAsString()).has("refreshToken")).isFalse();
        assertThat(cookieRefresh(cookieOf(login)).getStatus()).as("old session ended").isEqualTo(401);
        assertThat(cookieRefresh(cookieOf(changed)).getStatus()).isEqualTo(200);
    }

    @Test
    void otherClientsKeepTheTokenInTheBody() throws Exception {
        String user = register();
        JsonNode login = body(mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", user, "password", PW)))
            .andExpect(status().isOk()));
        assertThat(login.get("refreshToken").asString()).isNotBlank();
        MockHttpServletResponse r = mvc.perform(jsonBody(post("/api/auth/refresh"),
            Map.of("refreshToken", login.get("refreshToken").asString()))).andExpect(status().isOk())
            .andReturn().getResponse();
        assertThat(setCookie(r)).as("no cookie unless asked for").isNull();
        assertThat(json.readTree(r.getContentAsString()).get("refreshToken").asString()).isNotBlank();
    }

    @Test
    void aSessionEndsAtItsAbsoluteLimitHoweverOftenItRefreshes() throws Exception {
        String user = register();
        JsonNode login = body(mvc.perform(jsonBody(post("/api/auth/login"), Map.of("username", user, "password", PW)))
            .andExpect(status().isOk()));
        String sid = sessionOf(login);

        // New sessions end 30 days after login; the first token's idle expiry (14 days) comes first.
        Instant limit = jdbc.queryForObject("SELECT min(session_expires_at) FROM refresh_token WHERE family_id = ?::uuid",
            Instant.class, sid);
        assertThat(Duration.between(Instant.now(), limit)).isBetween(Duration.ofDays(30).minusMinutes(1),
            Duration.ofDays(30));
        assertThat(Instant.parse(login.get("refreshTokenExpiresAt").asString())).isBefore(limit);
        JsonNode list = body(mvc.perform(auth(get("/api/me/sessions"), login.get("token").asString())));
        assertThat(list.get(0).get("expiresAt").asString()).isNotBlank();

        // An hour before the limit, a refresh still works but its token cannot outlive the session.
        Instant soon = Instant.now().plus(Duration.ofHours(1)).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        jdbc.update("UPDATE refresh_token SET session_expires_at = ? WHERE family_id = ?::uuid",
            java.sql.Timestamp.from(soon), sid);
        JsonNode next = body(mvc.perform(jsonBody(post("/api/auth/refresh"),
            Map.of("refreshToken", login.get("refreshToken").asString()))).andExpect(status().isOk()));
        assertThat(Instant.parse(next.get("refreshTokenExpiresAt").asString())).isBeforeOrEqualTo(soon);

        // Past the limit the session is over, even though the token's own expiry is still ahead.
        jdbc.update("UPDATE refresh_token SET session_expires_at = now() - interval '1 second', "
            + "expires_at = now() + interval '1 day' WHERE family_id = ?::uuid", sid);
        mvc.perform(jsonBody(post("/api/auth/refresh"), Map.of("refreshToken", next.get("refreshToken").asString())))
            .andExpect(status().isUnauthorized());
        mvc.perform(auth(get("/api/me"), next.get("token").asString())).andExpect(status().isUnauthorized());
    }

    private String sessionOf(JsonNode tokens) throws Exception {
        String payload = tokens.get("token").asString().split("\\.")[1];
        return json.readTree(java.util.Base64.getUrlDecoder().decode(payload)).get("sid").asString();
    }
}
