package com.abhi.dsaledger.sync;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.jobs.JobQueue;
import com.abhi.dsaledger.leaderboard.ScoreService;
import com.abhi.dsaledger.notify.NotificationType;
import com.abhi.dsaledger.notify.Notifications;
import com.abhi.dsaledger.problem.Problem;
import com.abhi.dsaledger.problem.ProblemRepository;
import com.abhi.dsaledger.progress.SolvedProblem;
import com.abhi.dsaledger.progress.SolvedProblemRepository;
import com.abhi.dsaledger.sync.LeetCodeClient.AcceptedSubmission;
import com.abhi.dsaledger.user.AppUser;
import com.abhi.dsaledger.user.AppUserRepository;
import com.abhi.dsaledger.web.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Pulls a user's recent accepted LeetCode submissions and records the ones that match catalog slugs.
 * Syncs run as background jobs ({@link LeetCodeSyncJob}); this class enqueues them and does the work.
 * The HTTP call happens outside any transaction; only the short write afterwards holds a connection.
 */
@Service
public class LeetCodeSyncService {

    public record SyncResult(String status, int fetched, int matched, int newlySolved, String error) {
    }

    private static final Logger log = LoggerFactory.getLogger(LeetCodeSyncService.class);

    private final LeetCodeGateway leetCode;
    private final AppUserRepository users;
    private final ProblemRepository problems;
    private final SolvedProblemRepository solved;
    private final ScoreService scores;
    private final JobQueue jobs;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;
    private final Notifications notifications;
    private final int limit;
    private final int maxAttempts;

    public LeetCodeSyncService(LeetCodeGateway leetCode, AppUserRepository users, ProblemRepository problems,
                               SolvedProblemRepository solved, ScoreService scores, JobQueue jobs,
                               TransactionTemplate tx, MeterRegistry meters, DsaLedgerProperties props,
                               Notifications notifications) {
        this.leetCode = leetCode;
        this.notifications = notifications;
        this.users = users;
        this.problems = problems;
        this.solved = solved;
        this.scores = scores;
        this.jobs = jobs;
        this.tx = tx;
        this.meters = meters;
        this.limit = props.leetcode().recentLimit();
        this.maxAttempts = props.jobs().maxAttempts();
    }

    /**
     * Queues a sync for the user and returns the job id. A sync already queued or running for the user is
     * returned instead of adding a second one (dedupe key), so repeated clicks cost one LeetCode call.
     */
    public long enqueue(long userId) {
        return tx.execute(s -> {
            AppUser u = users.findById(userId).orElseThrow(() -> ApiException.notFound("user"));
            if (u.getLeetcodeUsername() == null) {
                throw ApiException.badRequest("link a LeetCode username first (PUT /api/me/leetcode)");
            }
            u.markSyncQueued();
            return jobs.enqueue(LeetCodeSyncJob.TYPE, Map.of("userId", userId), userId,
                LeetCodeSyncJob.TYPE + ":" + userId, maxAttempts);
        });
    }

    /** Queues a sync for every linked user; returns how many jobs are pending afterwards. */
    public int enqueueAll() {
        int n = 0;
        for (AppUser u : users.findByLeetcodeUsernameIsNotNull()) {
            try {
                enqueue(u.getId());
                n++;
            } catch (RuntimeException e) {
                // e.g. the user unlinked their account between the listing and this call
                log.warn("Skipping sync for user {}: {}", u.getId(), e.getMessage());
            }
        }
        return n;
    }

    /**
     * Runs one sync. Throws {@link LeetCodeClient.LeetCodeException} when LeetCode fails, so the job queue
     * can decide between retrying and giving up; {@link #markFailed} records the final failure.
     */
    public SyncResult syncUser(long userId) {
        String handle = tx.execute(s -> {
            AppUser u = users.findById(userId).orElseThrow(() -> ApiException.notFound("user"));
            if (u.getLeetcodeUsername() == null) {
                throw ApiException.badRequest("LeetCode account was unlinked");
            }
            u.markSyncRunning();
            return u.getLeetcodeUsername();
        });

        List<AcceptedSubmission> recent;
        try {
            recent = leetCode.recentAccepted(handle, limit);
        } catch (LeetCodeClient.LeetCodeException e) {
            meters.counter("dsaledger.sync.runs", "outcome", e.retryable() ? "retryable_error" : "rejected").increment();
            throw e;
        }

        SyncResult result = tx.execute(s -> record(userId, recent));
        meters.counter("dsaledger.sync.runs", "outcome", "ok").increment();
        meters.counter("dsaledger.sync.new_solves").increment(result.newlySolved());
        return result;
    }

    public void markRetrying(long userId, String error) {
        tx.executeWithoutResult(s -> users.findById(userId).ifPresent(u -> u.markSyncRetrying(error)));
    }

    /** Records the final failure, and tells the user (at most once a day, whatever the schedule). */
    public void markFailed(long userId, String error) {
        tx.executeWithoutResult(s -> users.findById(userId).ifPresent(u -> {
            u.markSyncFailed(error);
            notifications.queue(userId, NotificationType.SYNC_FAILED,
                Map.of("leetcodeUsername", String.valueOf(u.getLeetcodeUsername()), "error", String.valueOf(error)),
                Notifications.Key.once("sync-failed:" + userId + ":" + LocalDate.now(ZoneOffset.UTC)));
        }));
        log.warn("LeetCode sync failed for user {}: {}", userId, error);
    }

    private SyncResult record(long userId, List<AcceptedSubmission> recent) {
        // The list can repeat a problem (several accepted runs); keep the earliest acceptance.
        Map<String, AcceptedSubmission> earliest = recent.stream().collect(Collectors.toMap(
            AcceptedSubmission::titleSlug, Function.identity(),
            (a, b) -> Comparator.comparing(AcceptedSubmission::acceptedAt).compare(a, b) <= 0 ? a : b));
        List<Problem> matches = problems.findBySlugIn(earliest.keySet());
        int inserted = 0;
        for (Problem p : matches) {
            inserted += solved.insertIfAbsent(userId, p.getId(), earliest.get(p.getSlug()).acceptedAt(),
                SolvedProblem.Source.LEETCODE.name());
        }
        if (inserted > 0) {
            scores.recompute(userId);
        }
        int newlySolved = inserted;
        users.findById(userId).ifPresent(u -> {
            u.markSyncOk(Instant.now());
            if (newlySolved > 0) {
                notifications.queue(userId, NotificationType.SYNC_COMPLETED,
                    Map.of("newlySolved", newlySolved, "leetcodeUsername", String.valueOf(u.getLeetcodeUsername())),
                    Notifications.Key.collapsePending("sync-completed:" + userId));
            }
        });
        return new SyncResult("OK", earliest.size(), matches.size(), inserted, null);
    }
}
