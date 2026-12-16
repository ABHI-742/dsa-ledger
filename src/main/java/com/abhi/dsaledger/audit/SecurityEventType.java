package com.abhi.dsaledger.audit;

public enum SecurityEventType {
    REGISTERED,
    LOGIN_SUCCEEDED,
    LOGIN_FAILED,
    LOGIN_LOCKED_OUT,         // a failure that started or extended a lock
    LOGIN_REJECTED_LOCKED,    // an attempt refused because the name was locked
    LOGGED_OUT,
    SESSION_ENDED,
    OTHER_SESSIONS_ENDED,
    ALL_SESSIONS_ENDED,
    REFRESH_TOKEN_REUSE,
    PASSWORD_CHANGED,
    PASSWORD_RESET_REQUESTED,
    PASSWORD_RESET_COMPLETED,
    PASSWORD_RESET_REJECTED,
    EMAIL_CHANGED,
    EMAIL_VERIFIED,
    EMAIL_REVERTED,           // the previous address undid an email change
    NOTIFICATIONS_CHANGED,
    LEETCODE_LINKED,
    LLM_BUDGET_CHANGED,
    ADMIN_CREATED,
    ROLE_CHANGED,
    // Staff actions: user_id is who did it, details name the target.
    PROBLEMS_IMPORTED,
    PROBLEM_DELETED,
    LECTURE_ADDED,
    LECTURES_REINDEXED,
    LECTURE_DELETED,
    JOB_RETRIED
}
