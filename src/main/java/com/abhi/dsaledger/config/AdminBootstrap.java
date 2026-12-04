package com.abhi.dsaledger.config;

import com.abhi.dsaledger.user.AppUser;
import com.abhi.dsaledger.user.AppUserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** Creates the first admin from ADMIN_USERNAME / ADMIN_PASSWORD, if set. There is no other way to get the ADMIN role. */
@Component
public class AdminBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final DsaLedgerProperties props;
    private final AppUserRepository users;
    private final PasswordEncoder passwordEncoder;

    public AdminBootstrap(DsaLedgerProperties props, AppUserRepository users, PasswordEncoder passwordEncoder) {
        this.props = props;
        this.users = users;
        this.passwordEncoder = passwordEncoder;
    }

    @Override
    public void run(ApplicationArguments args) {
        String username = props.admin().username();
        String password = props.admin().password();
        if (!StringUtils.hasText(username) || !StringUtils.hasText(password)) {
            return;
        }
        if (users.existsByUsernameIgnoreCase(username)) {
            return;
        }
        users.save(new AppUser(username, passwordEncoder.encode(password), AppUser.Role.ADMIN));
        log.info("Created admin user '{}'", username);
    }
}
