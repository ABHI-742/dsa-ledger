package com.abhi.dsaledger.mail;

import java.util.Map;

import com.abhi.dsaledger.jobs.JobQueue;
import org.springframework.stereotype.Service;

/**
 * Queues account emails as background jobs (type {@value AccountEmailJob#TYPE}). Requests never send mail
 * themselves, so a slow or failing mail server cannot slow down a request, and a reset request takes the same
 * time whether or not the address belongs to an account. The job creates the link token at send time, so no
 * usable token is ever stored in the job table. Pending duplicates collapse into one job per user and kind.
 */
@Service
public class AccountEmails {

    public enum Kind { VERIFY_EMAIL, PASSWORD_RESET, PASSWORD_CHANGED_NOTICE }

    private final JobQueue jobs;

    public AccountEmails(JobQueue jobs) {
        this.jobs = jobs;
    }

    public void sendVerification(long userId) {
        enqueue(userId, Kind.VERIFY_EMAIL);
    }

    public void sendPasswordReset(long userId) {
        enqueue(userId, Kind.PASSWORD_RESET);
    }

    public void sendPasswordChangedNotice(long userId) {
        enqueue(userId, Kind.PASSWORD_CHANGED_NOTICE);
    }

    private void enqueue(long userId, Kind kind) {
        jobs.enqueue(AccountEmailJob.TYPE, Map.of("userId", userId, "kind", kind.name()), userId,
            AccountEmailJob.TYPE + ":" + userId + ":" + kind, 5);
    }
}
