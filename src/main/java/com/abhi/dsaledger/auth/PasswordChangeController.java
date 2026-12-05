package com.abhi.dsaledger.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PasswordChangeController {

    public record ChangePasswordRequest(@NotBlank @Size(max = 200) String currentPassword,
                                        @NotBlank @Size(max = 200) String newPassword) {
    }

    private final PasswordChangeService service;

    public PasswordChangeController(PasswordChangeService service) {
        this.service = service;
    }

    /**
     * Changes the password and ends every session of the account, this one included: all refresh tokens are
     * revoked and existing access tokens stop working. The response carries a fresh session for this client.
     */
    @PostMapping("/api/me/password")
    public AuthController.TokenResponse change(@AuthenticationPrincipal Jwt jwt,
                                               @Valid @RequestBody ChangePasswordRequest req,
                                               HttpServletRequest http) {
        return service.change(CurrentUser.id(jwt), req.currentPassword(), req.newPassword(), ClientInfo.of(http));
    }
}
