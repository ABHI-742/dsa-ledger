package com.abhi.dsaledger.auth;

import java.util.Map;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AccountRecoveryController {

    public record ResetRequest(@NotBlank @Email @Size(max = 254) String email) {
    }

    public record ResetConfirm(@NotBlank @Size(max = 100) String token, @NotBlank @Size(max = 200) String newPassword) {
    }

    public record VerifyRequest(@NotBlank @Size(max = 100) String token) {
    }

    public record EmailChange(@NotBlank @Email @Size(max = 254) String email,
                              @NotBlank @Size(max = 200) String currentPassword) {
    }

    static final Map<String, String> RESET_ACCEPTED = Map.of("message",
        "if the address is verified on an account, a reset link is on its way");

    private final AccountRecoveryService recovery;

    public AccountRecoveryController(AccountRecoveryService recovery) {
        this.recovery = recovery;
    }

    /** Same 202 answer whether or not the address belongs to an account. */
    @PostMapping("/api/auth/password-reset")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, String> requestReset(@Valid @RequestBody ResetRequest req) {
        recovery.requestReset(req.email());
        return RESET_ACCEPTED;
    }

    /** Sets the new password and logs the account out everywhere; the user then logs in with it. */
    @PostMapping("/api/auth/password-reset/confirm")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void confirmReset(@Valid @RequestBody ResetConfirm req) {
        recovery.completeReset(req.token(), req.newPassword());
    }

    @PostMapping("/api/auth/email/verify")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void verify(@Valid @RequestBody VerifyRequest req) {
        recovery.verifyEmail(req.token());
    }

    /** The link in the "your address changed" email, sent to the previous address. */
    @PostMapping("/api/auth/email/revert")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revertEmail(@Valid @RequestBody VerifyRequest req) {
        recovery.revertEmail(req.token());
    }

    @PutMapping("/api/me/email")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String, Object> changeEmail(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody EmailChange req) {
        recovery.changeEmail(CurrentUser.id(jwt), req.email(), req.currentPassword());
        return Map.of("email", req.email().trim(), "verified", false);
    }
}
