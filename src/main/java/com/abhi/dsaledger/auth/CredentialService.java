package com.abhi.dsaledger.auth;

import org.springframework.jdbc.core.JdbcTemplate;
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

    private final JdbcTemplate jdbc;
    private final RefreshTokenService refreshTokens;
    private final SessionVersions versions;

    public CredentialService(JdbcTemplate jdbc, RefreshTokenService refreshTokens, SessionVersions versions) {
        this.jdbc = jdbc;
        this.refreshTokens = refreshTokens;
        this.versions = versions;
    }

    public record Ended(int tokenVersion, int sessions) {
    }

    /** Stores the new hash, clears "password change required" and ends every session. */
    @Transactional
    public Ended replacePassword(long userId, String newHash) {
        Integer version = jdbc.queryForObject("""
            UPDATE app_user SET password_hash = ?, token_version = token_version + 1, password_change_required = FALSE
            WHERE id = ? RETURNING token_version
            """, Integer.class, newHash, userId);
        return finish(userId, version);
    }

    /** "Log out everywhere": every session and access token of the user, without touching the password. */
    @Transactional
    public Ended endAllSessions(long userId) {
        Integer version = jdbc.queryForObject(
            "UPDATE app_user SET token_version = token_version + 1 WHERE id = ? RETURNING token_version",
            Integer.class, userId);
        return finish(userId, version);
    }

    private Ended finish(long userId, int version) {
        int sessions = refreshTokens.revokeAll(userId);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                versions.publish(userId, version);
            }
        });
        return new Ended(version, sessions);
    }
}
