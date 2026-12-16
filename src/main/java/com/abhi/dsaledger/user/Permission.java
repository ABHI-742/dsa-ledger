package com.abhi.dsaledger.user;

import java.util.Arrays;
import java.util.Optional;

/**
 * What a role allows, one permission per kind of staff action. Endpoints check permissions, never role names
 * ({@code @PreAuthorize("hasAuthority('problems:write')")}), so which role may do what is decided in one place,
 * {@link AppUser.Role}, and adding a role is only a change there.
 */
public enum Permission {
    /** Import, edit and delete catalog problems. */
    PROBLEMS_WRITE("problems:write"),
    /** Add, reindex and delete lectures. */
    LECTURES_WRITE("lectures:write"),
    /** See any user's background job and the job queue. */
    JOBS_READ("jobs:read"),
    /** Retry dead jobs. */
    JOBS_MANAGE("jobs:manage"),
    /** Change users' roles. */
    USERS_MANAGE("users:manage"),
    /** Read the security audit log across accounts. */
    AUDIT_READ("audit:read"),
    /** Read model usage and cost across accounts. */
    USAGE_READ("usage:read");

    private final String authority;

    Permission(String authority) {
        this.authority = authority;
    }

    /** The granted authority string checked by {@code hasAuthority(...)}. */
    public String authority() {
        return authority;
    }

    public static Optional<Permission> fromAuthority(String authority) {
        return Arrays.stream(values()).filter(p -> p.authority.equals(authority)).findFirst();
    }
}
