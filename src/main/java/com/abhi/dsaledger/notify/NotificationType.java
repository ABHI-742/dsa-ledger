package com.abhi.dsaledger.notify;

import java.util.Arrays;
import java.util.Optional;

/**
 * Every kind of message the app sends. A {@code required} type cannot be turned off: it is part of using the
 * account (a reset link) or tells the owner about a possible break-in. The others follow the user's preference,
 * or {@code defaultEnabled} when they have not chosen; reminders and digests are opt-in.
 */
public enum NotificationType {
    VERIFY_EMAIL(Category.ACCOUNT, true, true, "Confirm a new email address"),
    PASSWORD_RESET(Category.ACCOUNT, true, true, "Password reset links you ask for"),
    PASSWORD_CHANGED(Category.SECURITY, true, true, "Your password was changed"),
    EMAIL_CHANGED(Category.SECURITY, true, true, "Your email address was changed (sent to the old address)"),
    ACCOUNT_LOCKED(Category.SECURITY, true, true, "Sign-in was locked after repeated wrong passwords"),
    SESSION_REUSED(Category.SECURITY, true, true, "A stolen session was detected and ended"),
    NEW_SIGN_IN(Category.SECURITY, false, true, "A sign-in from a browser or device not seen before"),
    SYNC_FAILED(Category.ACTIVITY, false, true, "Your LeetCode sync failed"),
    SYNC_COMPLETED(Category.ACTIVITY, false, false, "A LeetCode sync found new solves"),
    LECTURE_READY(Category.STAFF, false, true, "A lecture you added is ready to answer questions"),
    LECTURE_FAILED(Category.STAFF, false, true, "A lecture you added or re-indexed could not be indexed"),
    STREAK_REMINDER(Category.ACTIVITY, false, false, "Evening reminder when today's solve would keep your streak"),
    WEEKLY_DIGEST(Category.ACTIVITY, false, false, "Weekly summary of your progress");

    public enum Category { ACCOUNT, SECURITY, ACTIVITY, STAFF }

    private final Category category;
    private final boolean required;
    private final boolean defaultEnabled;
    private final String description;

    NotificationType(Category category, boolean required, boolean defaultEnabled, String description) {
        this.category = category;
        this.required = required;
        this.defaultEnabled = defaultEnabled;
        this.description = description;
    }

    public Category category() {
        return category;
    }

    public boolean required() {
        return required;
    }

    public boolean defaultEnabled() {
        return defaultEnabled;
    }

    public String description() {
        return description;
    }

    /** Sent to an address that is not verified yet: only the message that verifies it. */
    public boolean allowsUnverifiedAddress() {
        return this == VERIFY_EMAIL;
    }

    public static Optional<NotificationType> parse(String name) {
        return Arrays.stream(values()).filter(t -> t.name().equals(name)).findFirst();
    }
}
