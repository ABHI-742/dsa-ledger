package com.abhi.dsaledger.auth;

/** Too many wrong passwords for one account name in a row: answered 429 with Retry-After, password unchecked. */
public class LoginLockedException extends RuntimeException {

    private final long retryAfterSeconds;

    public LoginLockedException(long lockedForMillis) {
        super("too many failed logins for this account; retry later");
        this.retryAfterSeconds = Math.max(1, (lockedForMillis + 999) / 1000);
    }

    public long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
