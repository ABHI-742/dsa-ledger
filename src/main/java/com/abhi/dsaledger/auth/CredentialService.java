package com.abhi.dsaledger.auth;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The one way a password is replaced (change, reset) or every session is ended: store the hash, raise the token
 * version so all access tokens stop working, revoke every refresh token. Runs in the caller's transaction, or its
 * own; the new version reaches the Redis cache only after commit.
 */
@Service
public class CredentialService {

    private final JdbcClient jdbc;
    private final RefreshTokenService refreshTokens;
    private final SessionVersions versions;

    public CredentialService(JdbcClient jdbc, RefreshTokenService refreshTokens, SessionVersions versions) {
        this.jdbc = jdbc;
        this.refreshTokens = refreshTokens;
        this.versions = versions;
    }

    public record Ended(int tokenVersion, int sessions) {
    }

    /** Stores the new hash, clears "password change required" and ends every session. */
    @Transactional
    public Ended replacePassword(long userId, String newHash) {
        int version = jdbc.sql("""
            UPDATE app_user SET password_hash = ?, token_version = token_version + 1, password_change_required = FALSE,
                unsubscribe_secret = replace(gen_random_uuid()::text, '-', '') -- old unsubscribe links stop working
            WHERE id = ? RETURNING token_version
            """).param(newHash).param(userId).query(Integer.class).single();
        return finish(userId, version);
    }

    /** "Log out everywhere": every session and access token of the user, without touching the password. */
    @Transactional
    public Ended endAllSessions(long userId) {
        int version = jdbc.sql("""
            UPDATE app_user SET token_version = token_version + 1,
                unsubscribe_secret = replace(gen_random_uuid()::text, '-', '')
            WHERE id = ? RETURNING token_version
            """).param(userId).query(Integer.class).single();
        return finish(userId, version);
    }

    /**
     * Changes a user's role and raises their token version: their access tokens stop working at once, and the
     * next refresh (refresh tokens stay valid) issues tokens with the new role. Authorization reads the role from
     * the database anyway; the version bump makes the change visible past the cache immediately.
     */
    @Transactional
    public void changeRole(long userId, String role) {
        int version = jdbc.sql("UPDATE app_user SET role = ?, token_version = token_version + 1 WHERE id = ? RETURNING token_version")
            .param(role).param(userId).query(Integer.class).single();
        publishAfterCommit(userId, new SessionVersions.UserState(version, role));
    }

    private Ended finish(long userId, int version) {
        int sessions = refreshTokens.revokeAll(userId);
        String role = jdbc.sql("SELECT role FROM app_user WHERE id = ?").param(userId).query(String.class).single();
        publishAfterCommit(userId, new SessionVersions.UserState(version, role));
        return new Ended(version, sessions);
    }

    private void publishAfterCommit(long userId, SessionVersions.UserState state) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                versions.publish(userId, state);
            }
        });
    }
}
