package com.abhi.dsaledger.notify;

import org.jspecify.annotations.Nullable;

import java.util.Map;

/**
 * The title and one-paragraph text of an in-app notice, written when it is queued (an inbox row is never
 * re-rendered). Plain text; the web page escapes it. Never a link token: the inbox is read signed in.
 */
final class InboxText {

    record Text(String title, @Nullable String body) {
    }

    private InboxText() {
    }

    static Text of(NotificationType type, Map<String, ?> params) {
        return switch (type) {
            case PASSWORD_CHANGED -> new Text("Your password was changed",
                "If this was not you, reset your password now: every session was signed out.");
            case EMAIL_CHANGED -> new Text("Your email address was changed",
                "The account's address is now " + param(params, "newAddress")
                    + ". The previous address got a link to undo this.");
            case ACCOUNT_LOCKED -> new Text("Sign-in was locked",
                "Repeated wrong passwords from " + param(params, "ip") + " locked sign-in for "
                    + param(params, "lockSeconds") + " seconds.");
            case SESSION_REUSED -> new Text("A stolen session was ended",
                "A refresh token was used twice, so that session was signed out. Change your password if you did "
                    + "not cause this.");
            case NEW_SIGN_IN -> new Text("New sign-in",
                "A sign-in from " + param(params, "browser") + " (" + param(params, "ip") + ").");
            case SYNC_FAILED -> new Text("LeetCode sync failed",
                "Syncing " + param(params, "leetcodeUsername") + " failed: " + param(params, "error"));
            case SYNC_COMPLETED -> new Text("LeetCode sync found new solves",
                param(params, "newlySolved") + " new solve(s) from " + param(params, "leetcodeUsername") + ".");
            case LECTURE_READY -> new Text("Lecture ready",
                "\"" + param(params, "title") + "\" can now answer questions.");
            case LECTURE_FAILED -> new Text("Lecture indexing failed",
                "\"" + param(params, "title") + "\" could not be indexed: " + param(params, "error"));
            case REVIEW_DUE -> new Text("Problems due for review",
                param(params, "due") + " solved problem(s) are due for review today.");
            case ASSIGNMENT_CREATED -> new Text("New assignment in " + param(params, "cohort"),
                "\"" + param(params, "title") + "\": " + param(params, "problems") + " problem(s), due "
                    + param(params, "dueAt") + ".");
            case ASSIGNMENT_DUE_SOON -> new Text("Assignment due soon",
                "\"" + param(params, "title") + "\" in " + param(params, "cohort") + " is due " + param(params, "dueAt")
                    + "; " + param(params, "remaining") + " problem(s) left.");
            case AI_BUDGET_REACHED -> new Text("Today's AI budget is used up",
                "Answers use quoted lecture passages until midnight UTC, when the budget resets.");
            default -> new Text(type.description(), null);
        };
    }

    private static String param(Map<String, ?> params, String name) {
        Object v = params == null ? null : params.get(name);
        String s = v == null ? "unknown" : String.valueOf(v);
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }
}
