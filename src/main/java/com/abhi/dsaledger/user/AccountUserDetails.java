package com.abhi.dsaledger.user;

import java.util.Collection;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

/** The view of an {@link AppUser} that Spring Security's password authentication works with. */
public record AccountUserDetails(long id, String username, String passwordHash, AppUser.Role role, int tokenVersion,
                                 boolean passwordChangeRequired)
    implements UserDetails {

    static AccountUserDetails of(AppUser u) {
        return new AccountUserDetails(u.getId(), u.getUsername(), u.getPasswordHash(), u.getRole(), u.getTokenVersion(),
            u.isPasswordChangeRequired());
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return role.authorities();
    }

    @Override
    public String getPassword() {
        return passwordHash;
    }

    @Override
    public String getUsername() {
        return username;
    }
}
