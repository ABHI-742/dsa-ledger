package com.abhi.dsaledger.config;

import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.audit.SecurityEventType;
import com.abhi.dsaledger.auth.PasswordPolicy;
import com.abhi.dsaledger.user.AppUser;
import com.abhi.dsaledger.user.AppUserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Creates the first admin from ADMIN_USERNAME / ADMIN_PASSWORD, if set. There is no other way to get the ADMIN role.
 *
 * <ul>
 *   <li>The password must pass the same policy as everyone else's; otherwise the application refuses to start,
 *       rather than run with a weak admin password.</li>
 *   <li>Unless {@code dsaledger.admin.require-password-change} is false, the admin must choose a new password at
 *       first login: the bootstrap password lives in deployment config (env, a Kubernetes Secret) where more
 *       people and systems can read it than should hold admin rights.</li>
 * </ul>
 */
@Component
public class AdminBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrap.class);

    private final DsaLedgerProperties props;
    private final AppUserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final PasswordPolicy policy;
    private final SecurityAudit audit;

    public AdminBootstrap(DsaLedgerProperties props, AppUserRepository users, PasswordEncoder passwordEncoder,
                          PasswordPolicy policy, SecurityAudit audit) {
        this.props = props;
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.policy = policy;
        this.audit = audit;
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
        List<String> problems = policy.check(password, username);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("ADMIN_PASSWORD does not meet the password policy: it "
                + String.join("; it ", problems));
        }
        AppUser admin = new AppUser(username, java.util.Objects.requireNonNull(passwordEncoder.encode(password)),
            AppUser.Role.ADMIN);
        if (props.admin().requirePasswordChange()) {
            admin.requirePasswordChange();
        }
        admin = users.save(admin);
        log.info("Created admin user '{}'{}", username,
            admin.isPasswordChangeRequired() ? "; a new password must be set at first login" : "");
        audit.record(SecurityEventType.ADMIN_CREATED, admin.getId(), username,
            Map.of("passwordChangeRequired", admin.isPasswordChangeRequired()));
    }
}
