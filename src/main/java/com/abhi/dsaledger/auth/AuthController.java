package com.abhi.dsaledger.auth;

import com.abhi.dsaledger.user.AppUser;
import com.abhi.dsaledger.user.AppUserRepository;
import com.abhi.dsaledger.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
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

    public record RegisterRequest(
        @NotBlank @Size(min = 3, max = 40) @Pattern(regexp = "[A-Za-z0-9_.-]+") String username,
        @NotBlank @Size(min = 8, max = 72) String password) {
    }

    public record LoginRequest(@NotBlank String username, @NotBlank String password) {
    }

    public record RefreshRequest(@NotBlank @Size(max = 100) String refreshToken) {
    }

    /** {@code token} is the short-lived JWT for the Authorization header; {@code expiresIn} is in seconds. */
    public record TokenResponse(String token, String refreshToken, long expiresIn, String username, String role) {
    }

    private final AppUserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final TokenService tokens;
    private final RefreshTokenService refreshTokens;

    public AuthController(AppUserRepository users, PasswordEncoder passwordEncoder, TokenService tokens,
                          RefreshTokenService refreshTokens) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.tokens = tokens;
        this.refreshTokens = refreshTokens;
    }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public TokenResponse register(@Valid @RequestBody RegisterRequest req) {
        if (users.existsByUsernameIgnoreCase(req.username())) {
            throw ApiException.conflict("username already taken");
        }
        AppUser user = users.save(new AppUser(req.username(), passwordEncoder.encode(req.password()), AppUser.Role.USER));
        return response(user);
    }

    @PostMapping("/login")
    public TokenResponse login(@Valid @RequestBody LoginRequest req) {
        AppUser user = users.findByUsernameIgnoreCase(req.username())
            .filter(u -> passwordEncoder.matches(req.password(), u.getPasswordHash()))
            // Same answer for unknown user and wrong password.
            .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "invalid username or password"));
        return response(user);
    }

    /** Swaps a refresh token for a new access token and the next refresh token (the old one stops working). */
    @PostMapping("/refresh")
    @Transactional(noRollbackFor = ApiException.class)
    public TokenResponse refresh(@Valid @RequestBody RefreshRequest req) {
        RefreshTokenService.Issued next = refreshTokens.rotate(req.refreshToken());
        AppUser user = users.findById(next.userId())
            .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "invalid or expired refresh token"));
        return new TokenResponse(tokens.issue(user), next.token(), tokens.ttlSeconds(), user.getUsername(),
            user.getRole().name());
    }

    /** Ends the session: the refresh token's family is revoked. Access tokens expire on their own (minutes). */
    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void logout(@Valid @RequestBody RefreshRequest req) {
        refreshTokens.revoke(req.refreshToken());
    }

    private TokenResponse response(AppUser user) {
        return new TokenResponse(tokens.issue(user), refreshTokens.issue(user.getId()), tokens.ttlSeconds(),
            user.getUsername(), user.getRole().name());
    }
}
