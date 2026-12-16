package com.abhi.dsaledger.auth;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Map;

import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.audit.SecurityEventType;
import com.abhi.dsaledger.mail.AccountEmails;
import com.abhi.dsaledger.user.AccountUserDetails;
import com.abhi.dsaledger.user.AppUser;
import com.abhi.dsaledger.user.AppUserRepository;
import com.abhi.dsaledger.web.ApiException;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    /**
     * Field rules here; the password policy (length, common and breached passwords, username) is
     * {@link ValidPassword}. The email is optional: it is needed only to reset a forgotten password.
     */
    @ValidPassword
    public record RegisterRequest(
        @NotBlank @Size(min = 3, max = 40) @Pattern(regexp = "[A-Za-z0-9_.-]+",
            message = "may contain only letters, digits, '_', '.' and '-'") String username,
        @NotBlank @Size(max = 200) String password,
        @Email @Size(max = 254) String email) implements ValidPassword.Candidate {

        /** The email is optional: a blank one means none, and a given one is trimmed before it is validated. */
        public RegisterRequest {
            email = email == null || email.isBlank() ? null : email.trim();
        }
    }

    /** Sizes are capped so a login attempt cannot make the server hash megabytes. */
    public record LoginRequest(@NotBlank @Size(max = 40) String username, @NotBlank @Size(max = 200) String password) {
    }

    /** The body may be empty for a browser that keeps the refresh token in the cookie ({@link RefreshCookie}). */
    public record RefreshRequest(@Size(max = 100) String refreshToken) {
    }

    /**
     * {@code token} is the short-lived JWT for the Authorization header; {@code expiresIn} is in seconds. When
     * {@code passwordChangeRequired} is true the token works only for changing the password.
     * {@code refreshToken} is left out for cookie clients; {@code refreshTokenExpiresAt} is when it stops working
     * if unused, never later than the session's absolute limit.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record TokenResponse(String token, @Nullable String refreshToken, @Nullable Instant refreshTokenExpiresAt,
                                long expiresIn,
                                String username, String role, boolean passwordChangeRequired) {

        TokenResponse withoutRefreshToken() {
            return new TokenResponse(token, null, refreshTokenExpiresAt, expiresIn, username, role,
                passwordChangeRequired);
        }
    }

    private final AppUserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final PasswordAuthenticator authenticator;
    private final TokenService tokens;
    private final RefreshTokenService refreshTokens;
    private final SecurityAudit audit;
    private final AccountEmails emails;
    private final RefreshCookie cookie;
    private final org.springframework.transaction.support.TransactionTemplate registerTx;

    public AuthController(AppUserRepository users, PasswordEncoder passwordEncoder, PasswordAuthenticator authenticator,
                          TokenService tokens, RefreshTokenService refreshTokens, SecurityAudit audit,
                          AccountEmails emails, RefreshCookie cookie,
                          org.springframework.transaction.PlatformTransactionManager txManager) {
        this.registerTx = new org.springframework.transaction.support.TransactionTemplate(txManager);
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.authenticator = authenticator;
        this.tokens = tokens;
        this.refreshTokens = refreshTokens;
        this.audit = audit;
        this.emails = emails;
        this.cookie = cookie;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public TokenResponse register(@Valid @RequestBody RegisterRequest req, HttpServletRequest http,
                                  HttpServletResponse response) {
        if (users.existsByUsernameIgnoreCase(req.username())) {
            throw ApiException.conflict("username already taken");
        }
        // Hashing takes a quarter of a second on purpose: do it before the transaction holds a pooled connection.
        String hash = java.util.Objects.requireNonNull(passwordEncoder.encode(req.password()));
        return registerTx.execute(status -> createAccount(req, hash, http, response));
    }

    private TokenResponse createAccount(RegisterRequest req, String hash, HttpServletRequest http,
                                        HttpServletResponse response) {
        AppUser user = new AppUser(req.username(), hash, AppUser.Role.USER);
        if (req.email() != null) {
            user.changeEmail(req.email());
        }
        try {
            user = users.saveAndFlush(user);
        } catch (DataIntegrityViolationException e) {
            // Lost a race with a concurrent sign-up for the same name (unique index on lower(username)).
            throw ApiException.conflict("username already taken");
        }
        if (user.getEmail() != null) {
            emails.sendVerification(user.getId());
        }
        audit.record(SecurityEventType.REGISTERED, user.getId(), user.getUsername(),
            Map.of("withEmail", user.getEmail() != null));
        return cookie.deliver(start(TokenSubject.of(user), ClientInfo.of(http), refreshTokens, tokens), http, response);
    }

    @PostMapping("/login")
    public TokenResponse login(@Valid @RequestBody LoginRequest req, HttpServletRequest http,
                               HttpServletResponse response) {
        // Throws BadCredentialsException for an unknown user or a wrong password alike (401 via the handler),
        // LoginLockedException while the name is locked (429), and re-hashes an outdated stored hash.
        AccountUserDetails account = authenticator.authenticate(req.username(), req.password(), "login");
        return cookie.deliver(start(TokenSubject.of(account), ClientInfo.of(http), refreshTokens, tokens), http,
            response);
    }

    /**
     * Swaps a refresh token (from the body, or the cookie for browsers) for a new access token and the next
     * refresh token; the old one stops working.
     */
    @PostMapping("/refresh")
    @Transactional(noRollbackFor = ApiException.class)
    public TokenResponse refresh(@Valid @RequestBody(required = false) RefreshRequest req, HttpServletRequest http,
                                 HttpServletResponse response) {
        String presented = cookie.resolve(req == null ? null : req.refreshToken(), http)
            .orElseThrow(AuthController::invalidRefresh);
        try {
            RefreshTokenService.Issued next = refreshTokens.rotate(presented, ClientInfo.of(http));
            AppUser user = users.findById(next.userId()).orElseThrow(AuthController::invalidRefresh);
            TokenSubject subject = TokenSubject.of(user);
            return cookie.deliver(new TokenResponse(tokens.issue(subject, next.familyId()), next.token(),
                next.expiresAt(), tokens.ttlSeconds(), subject.username(), subject.role(),
                subject.passwordChangeRequired()), http, response);
        } catch (ApiException e) {
            if (cookie.wanted(http)) {
                cookie.clear(response); // a dead cookie is no use to keep sending
            }
            throw e;
        }
    }

    /** Ends this session: its refresh tokens are revoked, its access token stops working, the cookie is removed. */
    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@Valid @RequestBody(required = false) RefreshRequest req, HttpServletRequest http,
                       HttpServletResponse response) {
        cookie.resolve(req == null ? null : req.refreshToken(), http).flatMap(refreshTokens::revoke)
            .ifPresent(s -> audit.record(SecurityEventType.LOGGED_OUT, s.userId(), null,
                Map.of("session", s.familyId().toString())));
        cookie.clear(response);
    }

    private static ApiException invalidRefresh() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "invalid or expired refresh token");
    }

    /** A new session (refresh-token family) and its first access token. */
    static TokenResponse start(TokenSubject subject, ClientInfo client, RefreshTokenService refreshTokens,
                               TokenService tokens) {
        RefreshTokenService.Issued issued = refreshTokens.issue(subject.userId(), client);
        return new TokenResponse(tokens.issue(subject, issued.familyId()), issued.token(), issued.expiresAt(),
            tokens.ttlSeconds(), subject.username(), subject.role(), subject.passwordChangeRequired());
    }
}
