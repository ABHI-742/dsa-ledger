package com.abhi.dsaledger.sync;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.leaderboard.LeaderboardService;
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
 * The HTTP call happens outside any transaction; only the short write afterwards holds a connection.
 */
@Service
public class LeetCodeSyncService {

    public record SyncResult(String status, int fetched, int matched, int newlySolved, String error) {
    }

    private static final Logger log = LoggerFactory.getLogger(LeetCodeSyncService.class);

    private final LeetCodeClient client;
    private final AppUserRepository users;
    private final ProblemRepository problems;
    private final SolvedProblemRepository solved;
    private final LeaderboardService leaderboard;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;
    private final int limit;

    public LeetCodeSyncService(LeetCodeClient client, AppUserRepository users, ProblemRepository problems,
                               SolvedProblemRepository solved, LeaderboardService leaderboard,
                               TransactionTemplate tx, MeterRegistry meters, DsaLedgerProperties props) {
        this.client = client;
        this.users = users;
        this.problems = problems;
        this.solved = solved;
        this.leaderboard = leaderboard;
        this.tx = tx;
        this.meters = meters;
        this.limit = props.leetcode().recentLimit();
    }

    public SyncResult syncUser(long userId) {
        String handle = tx.execute(s -> {
            AppUser u = users.findById(userId).orElseThrow(() -> ApiException.notFound("user"));
            if (u.getLeetcodeUsername() == null) {
                throw ApiException.badRequest("link a LeetCode username first (PUT /api/me/leetcode)");
            }
            u.markSyncRunning();
            return u.getLeetcodeUsername();
        });

        List<AcceptedSubmission> recent;
        try {
            recent = client.recentAccepted(handle, limit);
        } catch (LeetCodeClient.LeetCodeException e) {
            tx.executeWithoutResult(s -> users.findById(userId).ifPresent(u -> u.markSyncFailed(e.getMessage())));
            meters.counter("dsaledger.sync.runs", "outcome", "failed").increment();
            log.warn("LeetCode sync failed for user {}: {}", userId, e.getMessage());
            return new SyncResult("FAILED", 0, 0, 0, e.getMessage());
        }

        SyncResult result = tx.execute(s -> record(userId, recent));
        meters.counter("dsaledger.sync.runs", "outcome", "ok").increment();
        meters.counter("dsaledger.sync.new_solves").increment(result.newlySolved());
        if (result.newlySolved() > 0) {
            leaderboard.evictAll();
        }
        return result;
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
        users.findById(userId).ifPresent(u -> u.markSyncOk(Instant.now()));
        return new SyncResult("OK", earliest.size(), matches.size(), inserted, null);
    }

    /** Syncs every linked user one after another; a failure for one user does not stop the rest. */
    public int syncAll() {
        int ok = 0;
        for (AppUser u : users.findByLeetcodeUsernameIsNotNull()) {
            try {
                if ("OK".equals(syncUser(u.getId()).status())) {
                    ok++;
                }
            } catch (RuntimeException e) {
                // e.g. the user unlinked their account between the listing and this call
                log.warn("Skipping sync for user {}: {}", u.getId(), e.getMessage());
            }
        }
        return ok;
    }
}
