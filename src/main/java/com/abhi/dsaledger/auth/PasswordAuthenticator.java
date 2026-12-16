package com.abhi.dsaledger.auth;

import com.abhi.dsaledger.user.AccountService;
import com.abhi.dsaledger.user.AccountUserDetails;
import java.util.Map;

import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.audit.SecurityEventType;
import com.abhi.dsaledger.notify.SecurityAlerts;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/**
 * Username/password checking with Spring Security's {@link DaoAuthenticationProvider} instead of hand-written
 * code. That gives three things for free:
 * <ul>
 *   <li>the same {@code BadCredentialsException} for an unknown user and a wrong password;</li>
 *   <li>a dummy hash comparison for unknown users, so response time does not reveal which usernames exist;</li>
 *   <li>automatic re-hashing through {@code UserDetailsPasswordService} when the encoder setting changed.</li>
 * </ul>
 * On top of that, {@link LoginThrottle} slows down guessing against one account: while a name is locked the
 * password is not checked at all.
 *
 * <p>It is kept out of the application context as a bean so it does not change how bearer tokens are checked.
 */
@Component
public class PasswordAuthenticator {

    private final AuthenticationManager manager;
    private final LoginThrottle throttle;
    private final SecurityAudit audit;
    private final SecurityAlerts alerts;

    public PasswordAuthenticator(AccountService accounts, PasswordEncoder passwordEncoder, LoginThrottle throttle,
                                 SecurityAudit audit, SecurityAlerts alerts) {
        this.throttle = throttle;
        this.audit = audit;
        this.alerts = alerts;
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(accounts);
        provider.setPasswordEncoder(passwordEncoder);
        provider.setUserDetailsPasswordService(accounts);
        this.manager = new ProviderManager(provider);
    }

    /**
     * @throws LoginLockedException while the account name is locked (429)
     * @throws AuthenticationException on bad credentials (401 via the global handler)
     */
    public AccountUserDetails authenticate(String username, String password, String purpose) {
        Map<String, String> detail = Map.of("purpose", purpose);
        long locked = throttle.lockedForMillis(username);
        if (locked > 0) {
            audit.record(SecurityEventType.LOGIN_REJECTED_LOCKED, null, username, detail);
            throw new LoginLockedException(locked);
        }
        AccountUserDetails account;
        try {
            account = (AccountUserDetails) java.util.Objects.requireNonNull(manager.authenticate(
                UsernamePasswordAuthenticationToken.unauthenticated(username, password)).getPrincipal());
        } catch (BadCredentialsException e) {
            long lock = throttle.recordFailure(username);
            audit.record(SecurityEventType.LOGIN_FAILED, null, username, detail);
            if (lock > 0) {
                audit.record(SecurityEventType.LOGIN_LOCKED_OUT, null, username,
                    Map.of("purpose", purpose, "lockSeconds", (lock + 999) / 1000));
                alerts.lockedOut(username, (lock + 999) / 1000);
            }
            throw e;
        }
        throttle.reset(username);
        alerts.beforeSuccessfulLogin(account.id(), purpose); // compares with earlier logins, so before recording
        audit.record(SecurityEventType.LOGIN_SUCCEEDED, account.id(), account.username(), detail);
        return account;
    }
}
