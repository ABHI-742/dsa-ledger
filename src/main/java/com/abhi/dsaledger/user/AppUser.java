package com.abhi.dsaledger.user;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.DynamicUpdate;

// Only changed columns are written, so an entity loaded before a password change (a sync job, say) cannot write
// the old hash or email back when it saves something unrelated.
@Entity
@DynamicUpdate
@Table(name = "app_user")
public class AppUser {

    /**
     * Roles and the permissions each grants. USER has none: everything a learner does is checked by ownership.
     * MODERATOR looks after content (problems, lectures) and the jobs that index it. ADMIN can do everything,
     * including managing roles and reading the audit log.
     */
    public enum Role {
        USER(EnumSet.noneOf(Permission.class)),
        MODERATOR(EnumSet.of(Permission.PROBLEMS_WRITE, Permission.LECTURES_WRITE, Permission.JOBS_READ,
            Permission.JOBS_MANAGE)),
        ADMIN(EnumSet.allOf(Permission.class));

        private final Set<Permission> permissions;

        Role(Set<Permission> permissions) {
            this.permissions = Collections.unmodifiableSet(permissions);
        }

        public Set<Permission> permissions() {
            return permissions;
        }

        public boolean can(Permission permission) {
            return permissions.contains(permission);
        }

        /** {@code ROLE_<name>} plus one authority per permission, as Spring Security checks them. */
        public List<GrantedAuthority> authorities() {
            List<GrantedAuthority> list = new ArrayList<>();
            list.add(new SimpleGrantedAuthority("ROLE_" + name()));
            permissions.forEach(p -> list.add(new SimpleGrantedAuthority(p.authority())));
            return List.copyOf(list);
        }

        /** Roles with at least one permission: the only ones let into {@code /api/admin/**} at all. */
        public static String[] staff() {
            return Arrays.stream(values()).filter(r -> !r.permissions.isEmpty()).map(Enum::name)
                .toArray(String[]::new);
        }

        public static Optional<Role> parse(@Nullable String name) {
            return Arrays.stream(values()).filter(r -> r.name().equals(name)).findFirst();
        }
    }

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
    private @Nullable String leetcodeUsername;

    @Enumerated(EnumType.STRING)
    @Column(name = "sync_status", nullable = false)
    private SyncStatus syncStatus = SyncStatus.NEVER;

    @Column(name = "sync_error")
    private @Nullable String syncError;

    @Column(name = "last_synced_at")
    private @Nullable Instant lastSyncedAt;

    @Column(name = "email")
    private @Nullable String email;

    @Column(name = "email_verified_at")
    private @Nullable Instant emailVerifiedAt;

    @Column(name = "password_change_required", nullable = false)
    private boolean passwordChangeRequired;

    /** Written only by SQL (password change), never by JPA, so a stale entity cannot lower it. */
    @Column(name = "token_version", nullable = false, insertable = false, updatable = false)
    private int tokenVersion;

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
    public @Nullable String getLeetcodeUsername() { return leetcodeUsername; }
    public SyncStatus getSyncStatus() { return syncStatus; }
    public @Nullable String getSyncError() { return syncError; }
    public @Nullable Instant getLastSyncedAt() { return lastSyncedAt; }
    public Instant getCreatedAt() { return createdAt; }
    public int getTokenVersion() { return tokenVersion; }
    public @Nullable String getEmail() { return email; }
    public @Nullable Instant getEmailVerifiedAt() { return emailVerifiedAt; }
    public boolean isEmailVerified() { return email != null && emailVerifiedAt != null; }
    public boolean isPasswordChangeRequired() { return passwordChangeRequired; }

    /** A new address starts unverified; reset links go only to verified addresses. */
    public void changeEmail(String email) {
        this.email = email;
        this.emailVerifiedAt = null;
    }

    public void markEmailVerified(Instant at) {
        this.emailVerifiedAt = at;
    }

    public void requirePasswordChange() {
        this.passwordChangeRequired = true;
    }

    public void setLeetcodeUsername(String leetcodeUsername) {
        this.leetcodeUsername = leetcodeUsername;
    }

    public void markSyncQueued() {
        this.syncStatus = SyncStatus.QUEUED;
    }

    /** A try failed for a temporary reason and another is scheduled: back to QUEUED, with the reason shown. */
    public void markSyncRetrying(@Nullable String error) {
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

    public void markSyncFailed(@Nullable String error) {
        this.syncStatus = SyncStatus.FAILED;
        this.syncError = error == null ? null : error.substring(0, Math.min(error.length(), 300));
    }
}
