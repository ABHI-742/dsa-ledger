package com.abhi.dsaledger.auth;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.audit.SecurityEventType;
import com.abhi.dsaledger.mail.AccountEmails;
import com.abhi.dsaledger.user.AccountUserDetails;
import com.abhi.dsaledger.user.AppUser;
import com.abhi.dsaledger.user.AppUserRepository;
import com.abhi.dsaledger.web.ApiException;
import com.abhi.dsaledger.web.FieldErrorsException;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Password change for a logged-in user. The current password is required even with a valid token, so a stolen
 * access token alone cannot take over the account, and wrong guesses count towards the account's login backoff.
 *
 * <p>The slow work (verifying and hashing, a quarter second each with bcrypt 12) happens before the transaction;
 * the transaction stores the hash, ends every session ({@link CredentialService}) and starts one new session,
 * which is returned. The account's verified email, if any, gets a notice.
 */
@Service
public class PasswordChangeService {

    private static final Logger log = LoggerFactory.getLogger(PasswordChangeService.class);

    private final AppUserRepository users;
    private final PasswordAuthenticator authenticator;
    private final PasswordPolicy policy;
    private final PasswordEncoder encoder;
    private final TransactionTemplate tx;
    private final CredentialService credentials;
    private final TokenService tokens;
    private final RefreshTokenService refreshTokens;
    private final SecurityAudit audit;
    private final AccountEmails emails;
    private final MeterRegistry meters;

    public PasswordChangeService(AppUserRepository users, PasswordAuthenticator authenticator, PasswordPolicy policy,
                                 PasswordEncoder encoder, TransactionTemplate tx, CredentialService credentials,
                                 TokenService tokens, RefreshTokenService refreshTokens, SecurityAudit audit,
                                 AccountEmails emails, MeterRegistry meters) {
        this.users = users;
        this.authenticator = authenticator;
        this.policy = policy;
        this.encoder = encoder;
        this.tx = tx;
        this.credentials = credentials;
        this.tokens = tokens;
        this.refreshTokens = refreshTokens;
        this.audit = audit;
        this.emails = emails;
        this.meters = meters;
    }

    public AuthController.TokenResponse change(long userId, String currentPassword, String newPassword,
                                               ClientInfo client) {
        AppUser user = users.findById(userId)
            .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "authentication required"));
        AccountUserDetails account;
        try {
            // Same path as login: honours the backoff (429 while locked) and counts a wrong password.
            account = authenticator.authenticate(user.getUsername(), currentPassword, "password-change");
        } catch (BadCredentialsException e) {
            throw new FieldErrorsException("currentPassword", List.of("is incorrect"));
        }

        List<String> problems = new ArrayList<>(policy.check(newPassword, account.username()));
        if (newPassword.equals(currentPassword)) {
            problems.add("must be different from the current password");
        }
        if (!problems.isEmpty()) {
            throw new FieldErrorsException("newPassword", problems);
        }
        String hash = java.util.Objects.requireNonNull(encoder.encode(newPassword));

        record Changed(CredentialService.Ended ended, AuthController.TokenResponse session) {
        }
        Changed changed = tx.execute(status -> {
            CredentialService.Ended ended = credentials.replacePassword(userId, hash);
            TokenSubject subject = TokenSubject.of(account).withTokenVersion(ended.tokenVersion(), false);
            return new Changed(ended, AuthController.start(subject, client, refreshTokens, tokens));
        });

        meters.counter("dsaledger.auth.password_changes").increment();
        log.info("User {} changed their password; ended {} sessions", userId, changed.ended().sessions());
        audit.record(SecurityEventType.PASSWORD_CHANGED, userId, account.username(),
            Map.of("endedSessions", changed.ended().sessions()));
        emails.sendPasswordChangedNotice(userId);
        return changed.session();
    }
}
