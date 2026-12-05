package com.abhi.dsaledger.mail;

import java.util.Map;

import com.abhi.dsaledger.auth.AccountTokens;
import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.jobs.JobHandler;
import com.abhi.dsaledger.user.AppUser;
import com.abhi.dsaledger.user.AppUserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

/**
 * Job "account-email" {userId, kind}. Decides at send time whether the email still applies (the address may have
 * changed or been verified meanwhile), creates the link token, and sends. A retry sends a fresh link, which
 * cancels the earlier one. The job result never contains the token.
 */
@Component
public class AccountEmailJob implements JobHandler {

    public static final String TYPE = "account-email";

    private final AppUserRepository users;
    private final AccountTokens tokens;
    private final Mailer mailer;
    private final DsaLedgerProperties.Account config;

    public AccountEmailJob(AppUserRepository users, AccountTokens tokens, Mailer mailer, DsaLedgerProperties props) {
        this.users = users;
        this.tokens = tokens;
        this.mailer = mailer;
        this.config = props.account();
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Object handle(JsonNode payload, Context ctx) {
        AccountEmails.Kind kind = AccountEmails.Kind.valueOf(payload.path("kind").asText());
        AppUser user = users.findById(payload.path("userId").asLong()).orElse(null);
        if (user == null || user.getEmail() == null) {
            return skipped(kind, "no email address");
        }
        String base = config.appBaseUrl().replaceAll("/+$", "");
        switch (kind) {
            case VERIFY_EMAIL -> {
                if (user.isEmailVerified()) {
                    return skipped(kind, "already verified");
                }
                String token = tokens.issue(user.getId(), AccountTokens.Purpose.VERIFY_EMAIL, user.getEmail(),
                    config.verifyTokenTtl());
                mailer.send(user.getEmail(), "Confirm your email for DSA Ledger", """
                    Hello %s,

                    Confirm this address so you can use it to reset your password:

                    %s/#verify-email=%s

                    The link works once and expires in %s. If you did not add this address, ignore this email.
                    """.formatted(user.getUsername(), base, token, human(config.verifyTokenTtl())));
            }
            case PASSWORD_RESET -> {
                if (!user.isEmailVerified()) {
                    return skipped(kind, "address not verified");
                }
                String token = tokens.issue(user.getId(), AccountTokens.Purpose.PASSWORD_RESET, user.getEmail(),
                    config.resetTokenTtl());
                mailer.send(user.getEmail(), "Reset your DSA Ledger password", """
                    Hello %s,

                    Someone asked to reset the password of your account. To choose a new one, open:

                    %s/#reset-password=%s

                    The link works once and expires in %s. Resetting logs you out on every device.
                    If you did not ask for this, ignore this email: your password stays as it is.
                    """.formatted(user.getUsername(), base, token, human(config.resetTokenTtl())));
            }
            case PASSWORD_CHANGED_NOTICE -> {
                if (!user.isEmailVerified()) {
                    return skipped(kind, "address not verified");
                }
                mailer.send(user.getEmail(), "Your DSA Ledger password was changed", """
                    Hello %s,

                    The password of your account was just changed, and every session was logged out.

                    If this was not you, reset your password now at %s/ (Account, "Forgot password").
                    """.formatted(user.getUsername(), base));
            }
        }
        return Map.of("sent", true, "kind", kind.name());
    }

    private static Map<String, Object> skipped(AccountEmails.Kind kind, String why) {
        return Map.of("sent", false, "kind", kind.name(), "reason", why);
    }

    private static String human(java.time.Duration d) {
        long n = d.toHours() >= 1 ? d.toHours() : d.toMinutes();
        String unit = d.toHours() >= 1 ? "hour" : "minute";
        return n + " " + unit + (n == 1 ? "" : "s");
    }
}
