package com.abhi.dsaledger.auth;

import java.util.Map;

import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.audit.SecurityEventType;
import com.abhi.dsaledger.mail.AccountEmails;
import com.abhi.dsaledger.user.AccountUserDetails;
import com.abhi.dsaledger.user.AppUser;
import com.abhi.dsaledger.user.AppUserRepository;
import com.abhi.dsaledger.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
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
    }

    /** Sizes are capped so a login attempt cannot make the server hash megabytes. */
    public record LoginRequest(@NotBlank @Size(max = 40) String username, @NotBlank @Size(max = 200) String password) {
    }

    public record RefreshRequest(@NotBlank @Size(max = 100) String refreshToken) {
    }

    /**
     * {@code token} is the short-lived JWT for the Authorization header; {@code expiresIn} is in seconds. When
     * {@code passwordChangeRequired} is true the token works only for changing the password.
     */
    public record TokenResponse(String token, String refreshToken, long expiresIn, String username, String role,
                                boolean passwordChangeRequired) {
    }

    private final AppUserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final PasswordAuthenticator authenticator;
    private final TokenService tokens;
    private final RefreshTokenService refreshTokens;
    private final SecurityAudit audit;
    private final AccountEmails emails;

    public AuthController(AppUserRepository users, PasswordEncoder passwordEncoder, PasswordAuthenticator authenticator,
                          TokenService tokens, RefreshTokenService refreshTokens, SecurityAudit audit,
                          AccountEmails emails) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.authenticator = authenticator;
        this.tokens = tokens;
        this.refreshTokens = refreshTokens;
        this.audit = audit;
        this.emails = emails;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public TokenResponse register(@Valid @RequestBody RegisterRequest req, HttpServletRequest http) {
        if (users.existsByUsernameIgnoreCase(req.username())) {
            throw ApiException.conflict("username already taken");
        }
        AppUser user = new AppUser(req.username(), passwordEncoder.encode(req.password()), AppUser.Role.USER);
        if (req.email() != null && !req.email().isBlank()) {
            user.changeEmail(req.email().trim());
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
        return start(TokenSubject.of(user), ClientInfo.of(http), refreshTokens, tokens);
    }

    @PostMapping("/login")
    public TokenResponse login(@Valid @RequestBody LoginRequest req, HttpServletRequest http) {
        // Throws BadCredentialsException for an unknown user or a wrong password alike (401 via the handler),
        // LoginLockedException while the name is locked (429), and re-hashes an outdated stored hash.
        AccountUserDetails account = authenticator.authenticate(req.username(), req.password(), "login");
        return start(TokenSubject.of(account), ClientInfo.of(http), refreshTokens, tokens);
    }

    /** Swaps a refresh token for a new access token and the next refresh token (the old one stops working). */
    @PostMapping("/refresh")
    @Transactional(noRollbackFor = ApiException.class)
    public TokenResponse refresh(@Valid @RequestBody RefreshRequest req, HttpServletRequest http) {
        RefreshTokenService.Issued next = refreshTokens.rotate(req.refreshToken(), ClientInfo.of(http));
        AppUser user = users.findById(next.userId())
            .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "invalid or expired refresh token"));
        TokenSubject subject = TokenSubject.of(user);
        return new TokenResponse(tokens.issue(subject, next.familyId()), next.token(), tokens.ttlSeconds(),
            subject.username(), subject.role(), subject.passwordChangeRequired());
    }

    /** Ends this session: its refresh tokens are revoked and its access token stops working. */
    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@Valid @RequestBody RefreshRequest req) {
        refreshTokens.revoke(req.refreshToken()).ifPresent(s -> audit.record(SecurityEventType.LOGGED_OUT,
            s.userId(), null, Map.of("session", s.familyId().toString())));
    }

    /** A new session (refresh-token family) and its first access token. */
    static TokenResponse start(TokenSubject subject, ClientInfo client, RefreshTokenService refreshTokens,
                               TokenService tokens) {
        RefreshTokenService.Issued issued = refreshTokens.issue(subject.userId(), client);
        return new TokenResponse(tokens.issue(subject, issued.familyId()), issued.token(), tokens.ttlSeconds(),
            subject.username(), subject.role(), subject.passwordChangeRequired());
    }
}
