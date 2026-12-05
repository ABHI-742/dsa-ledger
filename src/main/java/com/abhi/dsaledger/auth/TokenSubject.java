package com.abhi.dsaledger.auth;

import com.abhi.dsaledger.user.AccountUserDetails;
import com.abhi.dsaledger.user.AppUser;

/** What an access token says about its user. */
public record TokenSubject(long userId, String username, String role, int tokenVersion,
                           boolean passwordChangeRequired) {

    public static TokenSubject of(AppUser u) {
        return new TokenSubject(u.getId(), u.getUsername(), u.getRole().name(), u.getTokenVersion(),
            u.isPasswordChangeRequired());
    }

    public static TokenSubject of(AccountUserDetails a) {
        return new TokenSubject(a.id(), a.username(), a.role().name(), a.tokenVersion(), a.passwordChangeRequired());
    }

    public TokenSubject withTokenVersion(int version, boolean changeRequired) {
        return new TokenSubject(userId, username, role, version, changeRequired);
    }
}
