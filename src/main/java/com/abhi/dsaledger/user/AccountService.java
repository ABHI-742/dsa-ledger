package com.abhi.dsaledger.user;

import org.jspecify.annotations.Nullable;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsPasswordService;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Spring Security's two user-store interfaces. {@link UserDetailsService} loads an account for a login
 * attempt; {@link UserDetailsPasswordService} is called by the authentication provider after a successful
 * login whose stored hash the {@code PasswordEncoder} wants upgraded (other algorithm, lower bcrypt cost).
 */
@Service
public class AccountService implements UserDetailsService, UserDetailsPasswordService {

    private static final Logger log = LoggerFactory.getLogger(AccountService.class);

    private final AppUserRepository users;
    private final MeterRegistry meters;

    public AccountService(AppUserRepository users, MeterRegistry meters) {
        this.users = users;
        this.meters = meters;
    }

    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String username) {
        return users.findByUsernameIgnoreCase(username.trim())
            .map(AccountUserDetails::of)
            .orElseThrow(() -> new UsernameNotFoundException("no such user"));
    }

    @Override
    @Transactional
    public UserDetails updatePassword(UserDetails user, @Nullable String newEncodedPassword) {
        AccountUserDetails account = (AccountUserDetails) user;
        java.util.Objects.requireNonNull(newEncodedPassword, "no new password hash");
        // Conditional: if the password was changed since this login read it, keep the new one.
        if (users.replacePasswordHash(account.id(), account.passwordHash(), newEncodedPassword) == 1) {
            meters.counter("dsaledger.auth.password_rehash").increment();
            log.info("Re-hashed the password of user {} with the current encoder", account.id());
        }
        return new AccountUserDetails(account.id(), account.username(), newEncodedPassword, account.role(),
            account.tokenVersion(), account.passwordChangeRequired());
    }
}
