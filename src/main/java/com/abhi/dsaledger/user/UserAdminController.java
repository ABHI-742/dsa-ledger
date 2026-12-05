package com.abhi.dsaledger.user;

import org.springframework.security.access.prepost.PreAuthorize;
import java.util.Map;

import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.audit.SecurityEventType;
import com.abhi.dsaledger.auth.CredentialService;
import com.abhi.dsaledger.auth.CurrentUser;
import com.abhi.dsaledger.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class UserAdminController {

    public record RoleChange(@NotNull AppUser.Role role) {
    }

    private final AppUserRepository users;
    private final CredentialService credentials;
    private final JdbcTemplate jdbc;
    private final SecurityAudit audit;

    public UserAdminController(AppUserRepository users, CredentialService credentials, JdbcTemplate jdbc,
                               SecurityAudit audit) {
        this.users = users;
        this.credentials = credentials;
        this.jdbc = jdbc;
        this.audit = audit;
    }

    /**
     * Sets a user's role (USER, MODERATOR or ADMIN). Takes effect on the user's next request: authorization reads the role
     * from the database, and the user's current access tokens stop working (their next refresh carries the new
     * role). The last admin cannot be demoted.
     */
    @PutMapping("/api/admin/users/{id}/role")
    @PreAuthorize("hasAuthority('users:manage')")
    @Transactional
    public Map<String, Object> changeRole(@AuthenticationPrincipal Jwt jwt, @PathVariable long id,
                                          @Valid @RequestBody RoleChange req) {
        AppUser user = users.findById(id).orElseThrow(() -> ApiException.notFound("user"));
        AppUser.Role previous = user.getRole();
        if (previous != req.role()) {
            if (previous == AppUser.Role.ADMIN) {
                // Lock the admin rows so two concurrent demotions cannot both pass the check.
                Integer admins = jdbc.queryForObject(
                    "SELECT count(*) FROM (SELECT id FROM app_user WHERE role = 'ADMIN' FOR UPDATE) a", Integer.class);
                if (admins != null && admins <= 1) {
                    throw ApiException.conflict("cannot remove the last admin");
                }
            }
            credentials.changeRole(id, req.role().name());
            audit.record(SecurityEventType.ROLE_CHANGED, id, user.getUsername(),
                Map.of("from", previous.name(), "to", req.role().name(), "by", CurrentUser.id(jwt)));
        }
        return Map.of("id", id, "username", user.getUsername(), "role", req.role().name());
    }
}
