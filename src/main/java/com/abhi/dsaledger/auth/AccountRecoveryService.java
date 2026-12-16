package com.abhi.dsaledger.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.audit.SecurityEventType;
import com.abhi.dsaledger.notify.SecurityAlerts;
import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.mail.AccountEmails;
import com.abhi.dsaledger.ratelimit.RateLimiter;
import com.abhi.dsaledger.user.AccountUserDetails;
import com.abhi.dsaledger.user.AppUser;
import com.abhi.dsaledger.user.AppUserRepository;
import com.abhi.dsaledger.web.ApiException;
import com.abhi.dsaledger.web.FieldErrorsException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Forgotten-password reset and email verification.
 *
 * <p>Reset: a request names an email address and always gets the same answer, so it cannot be used to find out
 * which addresses have accounts. If the address is verified on an account, a link with a single-use token is
 * mailed (by a background job, so the response time is the same either way). Requests per address are limited;
 * extra ones are dropped silently. Using the link sets a new password and ends every session of the account.
 *
 * <p>Verification: an address is unverified until its owner opens the link sent to it. Only verified addresses
 * receive reset links, so typing someone else's address into your profile gives you nothing.
 */
@Service
public class AccountRecoveryService {

    private static final Logger log = LoggerFactory.getLogger(AccountRecoveryService.class);
    private static final String INVALID_LINK = "the link is invalid or has expired";

    private final AppUserRepository users;
    private final AccountTokens tokens;
    private final AccountEmails emails;
    private final PasswordPolicy policy;
    private final PasswordEncoder encoder;
    private final PasswordAuthenticator authenticator;
    private final CredentialService credentials;
    private final LoginThrottle throttle;
    private final RateLimiter limiter;
    private final SecurityAudit audit;
    private final SecurityAlerts alerts;
    private final TransactionTemplate tx;
    private final RateLimiter.Limit perAddress;
    private final RateLimiter.Limit emailChanges;
    private final JdbcClient jdbc;

    public AccountRecoveryService(AppUserRepository users, AccountTokens tokens, AccountEmails emails,
                                  PasswordPolicy policy, PasswordEncoder encoder, PasswordAuthenticator authenticator,
                                  CredentialService credentials, LoginThrottle throttle, RateLimiter limiter,
                                  SecurityAudit audit, SecurityAlerts alerts, TransactionTemplate tx,
                                  DsaLedgerProperties props, JdbcClient jdbc) {
        this.jdbc = jdbc;
        this.alerts = alerts;
        this.users = users;
        this.tokens = tokens;
        this.emails = emails;
        this.policy = policy;
        this.encoder = encoder;
        this.authenticator = authenticator;
        this.credentials = credentials;
        this.throttle = throttle;
        this.limiter = limiter;
        this.audit = audit;
        this.tx = tx;
        int perHour = props.account().resetRequestsPerHour();
        this.perAddress = new RateLimiter.Limit("reset-email", perHour, Duration.ofHours(1), perHour);
        this.emailChanges = new RateLimiter.Limit("email-change", 3, Duration.ofHours(1), 3);
    }

    /** Always returns normally: the caller answers the same whether or not anything was sent. */
    public void requestReset(String email) {
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        if (!limiter.check(perAddress, "email:" + sha256(normalized)).allowed()) {
            log.info("Password reset requests for one address over the hourly limit; dropping");
            return;
        }
        Optional<AppUser> user = users.findByVerifiedEmail(normalized);
        user.ifPresent(u -> emails.sendPasswordReset(u.getId()));
        audit.record(SecurityEventType.PASSWORD_RESET_REQUESTED, user.map(AppUser::getId).orElse(null),
            user.map(AppUser::getUsername).orElse(null), Map.of("matchedAccount", user.isPresent()));
    }

    public void completeReset(String token, String newPassword) {
        AccountTokens.Token found = tokens.find(token, AccountTokens.Purpose.PASSWORD_RESET)
            .orElseThrow(this::rejectedReset);
        AppUser user = users.findById(found.userId()).orElseThrow(this::rejectedReset);
        // The link is only good for the address it was sent to, while that address is still verified on the account.
        if (!user.isEmailVerified() || !found.email().equalsIgnoreCase(user.getEmail())) {
            throw rejectedReset();
        }
        List<String> problems = policy.check(newPassword, user.getUsername());
        if (!problems.isEmpty()) {
            throw new FieldErrorsException("newPassword", problems);
        }
        String hash = java.util.Objects.requireNonNull(encoder.encode(newPassword));
        CredentialService.Ended ended = tx.execute(status -> {
            if (!tokens.consume(found)) {
                throw rejectedReset();
            }
            tokens.cancel(user.getId(), AccountTokens.Purpose.PASSWORD_RESET);
            return credentials.replacePassword(user.getId(), hash);
        });
        throttle.reset(user.getUsername()); // the rightful owner is back in: lift any lock left by guessers
        audit.record(SecurityEventType.PASSWORD_RESET_COMPLETED, user.getId(), user.getUsername(),
            Map.of("endedSessions", ended.sessions()));
        emails.sendPasswordChangedNotice(user.getId());
    }

    public void verifyEmail(String token) {
        AccountTokens.Token found = tokens.find(token, AccountTokens.Purpose.VERIFY_EMAIL)
            .orElseThrow(() -> ApiException.badRequest(INVALID_LINK));
        try {
            tx.executeWithoutResult(status -> {
                AppUser user = users.findById(found.userId()).orElseThrow(() -> ApiException.badRequest(INVALID_LINK));
                if (user.getEmail() == null || !user.getEmail().equalsIgnoreCase(found.email())
                    || !tokens.consume(found)) {
                    throw ApiException.badRequest(INVALID_LINK);
                }
                user.markEmailVerified(Instant.now());
                users.saveAndFlush(user);
            });
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("this address is already verified on another account");
        }
        audit.record(SecurityEventType.EMAIL_VERIFIED, found.userId(), null);
    }

    /** Sets a new, unverified address (current password required) and mails it a verification link. */
    public void changeEmail(long userId, String email, String currentPassword) {
        // Each change mails a link to the new address: without a limit, one account could flood any inbox.
        RateLimiter.Result allowed = limiter.check(emailChanges, "user:" + userId);
        if (!allowed.allowed()) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS,
                "too many email changes; try again in " + Math.max(1, allowed.retryAfterMillis() / 60_000) + " min");
        }
        AppUser current = users.findById(userId)
            .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "authentication required"));
        AccountUserDetails account;
        try {
            account = authenticator.authenticate(current.getUsername(), currentPassword, "email-change");
        } catch (BadCredentialsException e) {
            throw new FieldErrorsException("currentPassword", List.of("is incorrect"));
        }
        boolean hadVerified = current.isEmailVerified();
        String previousVerified = hadVerified ? current.getEmail() : null;
        tx.executeWithoutResult(status -> {
            AppUser user = users.findById(account.id()).orElseThrow();
            user.changeEmail(email.trim());
            users.saveAndFlush(user);
            // The verified address it replaces can undo the change for a while. A second change inside that window
            // keeps the first address: that is the owner's, if the changes were someone else's.
            jdbc.sql("""
                UPDATE app_user SET
                    previous_email = CASE WHEN previous_email_until > now() THEN previous_email ELSE ? END,
                    previous_email_until = CASE WHEN previous_email_until > now() THEN previous_email_until
                                                WHEN ?::text IS NULL THEN NULL
                                                ELSE now() + make_interval(secs => ?) END
                WHERE id = ?
                """).param(previousVerified).param(previousVerified).param(AccountRecoveryWindow.REVERT.toSeconds()).param(user.getId()).update();
            // Links sent to the old address must stop working.
            tokens.cancel(user.getId(), AccountTokens.Purpose.PASSWORD_RESET);
            tokens.cancel(user.getId(), AccountTokens.Purpose.VERIFY_EMAIL);
            emails.sendVerification(user.getId());
        });
        audit.record(SecurityEventType.EMAIL_CHANGED, userId, account.username(),
            Map.of("previousWasVerified", hadVerified));
        alerts.emailChanged(userId, previousVerified, email.trim());
    }

    /**
     * Undoes an email change from the link sent to the previous address: puts that address back (verified), clears
     * the password and ends every session, so whoever made the change is out, and mails a reset link to the restored
     * address so its owner can choose a new password.
     */
    public void revertEmail(String token) {
        AccountTokens.Token found = tokens.find(token, AccountTokens.Purpose.REVERT_EMAIL)
            .orElseThrow(() -> ApiException.badRequest(INVALID_LINK));
        String unusable = java.util.Objects.requireNonNull(encoder.encode(java.util.UUID.randomUUID().toString()));
        try {
            tx.executeWithoutResult(status -> {
                if (!tokens.consume(found)) {
                    throw ApiException.badRequest(INVALID_LINK);
                }
                AppUser user = users.findById(found.userId()).orElseThrow(() -> ApiException.badRequest(INVALID_LINK));
                user.changeEmail(found.email());
                user.markEmailVerified(Instant.now());
                users.saveAndFlush(user);
                jdbc.sql("UPDATE app_user SET previous_email = NULL, previous_email_until = NULL WHERE id = ?")
                    .param(user.getId()).update();
                for (AccountTokens.Purpose p : AccountTokens.Purpose.values()) {
                    tokens.cancel(user.getId(), p);
                }
                credentials.replacePassword(user.getId(), unusable);
                emails.sendPasswordReset(user.getId());
            });
        } catch (DataIntegrityViolationException e) {
            throw ApiException.conflict("this address is now verified on another account");
        }
        AppUser user = users.findById(found.userId()).orElseThrow();
        throttle.reset(user.getUsername());
        audit.record(SecurityEventType.EMAIL_REVERTED, user.getId(), user.getUsername());
    }

    private ApiException rejectedReset() {
        audit.record(SecurityEventType.PASSWORD_RESET_REJECTED, null, null);
        return ApiException.badRequest(INVALID_LINK);
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(s.getBytes(StandardCharsets.UTF_8)), 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
