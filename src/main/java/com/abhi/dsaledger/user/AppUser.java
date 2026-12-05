package com.abhi.dsaledger.user;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "app_user")
public class AppUser {

    public enum Role { USER, ADMIN }

    public enum SyncStatus { NEVER, QUEUED, RUNNING, OK, FAILED }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true)
    private String username;

    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Role role = Role.USER;

    @Column(name = "leetcode_username")
    private String leetcodeUsername;

    @Enumerated(EnumType.STRING)
    @Column(name = "sync_status", nullable = false)
    private SyncStatus syncStatus = SyncStatus.NEVER;

    @Column(name = "sync_error")
    private String syncError;

    @Column(name = "last_synced_at")
    private Instant lastSyncedAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    protected AppUser() {
    }

    public AppUser(String username, String passwordHash, Role role) {
        this.username = username;
        this.passwordHash = passwordHash;
        this.role = role;
    }

    public Long getId() { return id; }
    public String getUsername() { return username; }
    public String getPasswordHash() { return passwordHash; }
    public Role getRole() { return role; }
    public String getLeetcodeUsername() { return leetcodeUsername; }
    public SyncStatus getSyncStatus() { return syncStatus; }
    public String getSyncError() { return syncError; }
    public Instant getLastSyncedAt() { return lastSyncedAt; }
    public Instant getCreatedAt() { return createdAt; }

    public void setLeetcodeUsername(String leetcodeUsername) {
        this.leetcodeUsername = leetcodeUsername;
    }

    public void markSyncQueued() {
        this.syncStatus = SyncStatus.QUEUED;
    }

    /** A try failed for a temporary reason and another is scheduled: back to QUEUED, with the reason shown. */
    public void markSyncRetrying(String error) {
        this.syncStatus = SyncStatus.QUEUED;
        this.syncError = error == null ? null : error.substring(0, Math.min(error.length(), 300));
    }

    public void markSyncRunning() {
        this.syncStatus = SyncStatus.RUNNING;
    }

    public void markSyncOk(Instant at) {
        this.syncStatus = SyncStatus.OK;
        this.syncError = null;
        this.lastSyncedAt = at;
    }

    public void markSyncFailed(String error) {
        this.syncStatus = SyncStatus.FAILED;
        this.syncError = error == null ? null : error.substring(0, Math.min(error.length(), 300));
    }
}
