package com.abhi.dsaledger.progress;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.audit.SecurityEventType;
import com.abhi.dsaledger.auth.CurrentUser;
import com.abhi.dsaledger.leaderboard.ScoreService;
import com.abhi.dsaledger.problem.Problem;
import com.abhi.dsaledger.problem.ProblemRepository;
import com.abhi.dsaledger.sync.LeetCodeSyncService;
import com.abhi.dsaledger.user.AppUser;
import com.abhi.dsaledger.user.AppUserRepository;
import com.abhi.dsaledger.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/me")
public class ProgressController {

    /**
     * {@code leetcodeVerified} is false until the user has shown the linked account is theirs; until then
     * {@code leetcodeVerificationCode} is the code to put in that account's "About me" before
     * {@code POST /api/me/leetcode/verify}.
     */
    public record Profile(String username, String role, @Nullable String leetcodeUsername, String syncStatus,
                          @Nullable String syncError, @Nullable Instant lastSyncedAt, int solved,
                          @Nullable String email, boolean emailVerified, boolean passwordChangeRequired,
                          boolean leetcodeVerified, @Nullable String leetcodeVerificationCode) {
    }

    public record SolvedView(String slug, String title, Problem.Difficulty difficulty, Instant solvedAt,
                             SolvedProblem.Source source) {
    }

    public record LeetCodeLink(@Size(max = 60) @Pattern(regexp = "[A-Za-z0-9_-]*") String username) {
    }

    private final AppUserRepository users;
    private final ProblemRepository problems;
    private final SolvedProblemRepository solved;
    private final ScoreService scores;
    private final LeetCodeSyncService sync;
    private final SecurityAudit audit;

    public ProgressController(AppUserRepository users, ProblemRepository problems, SolvedProblemRepository solved,
                              ScoreService scores, LeetCodeSyncService sync, SecurityAudit audit) {
        this.audit = audit;
        this.users = users;
        this.problems = problems;
        this.solved = solved;
        this.scores = scores;
        this.sync = sync;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public Profile me(@AuthenticationPrincipal Jwt jwt) {
        AppUser u = user(jwt);
        LeetCodeSyncService.Ownership own = u.getLeetcodeUsername() == null
            ? new LeetCodeSyncService.Ownership(false, null) : sync.ownership(u.getId());
        return new Profile(u.getUsername(), u.getRole().name(), u.getLeetcodeUsername(), u.getSyncStatus().name(),
            u.getSyncError(), u.getLastSyncedAt(), solved.countForUser(u.getId()), u.getEmail(), u.isEmailVerified(),
            u.isPasswordChangeRequired(), own.verified(), own.code());
    }

    @GetMapping("/solved")
    @Transactional(readOnly = true)
    public List<SolvedView> solved(@AuthenticationPrincipal Jwt jwt) {
        return solved.findAllForUser(CurrentUser.id(jwt)).stream()
            .map(s -> new SolvedView(s.getProblem().getSlug(), s.getProblem().getTitle(),
                s.getProblem().getDifficulty(), s.getSolvedAt(), s.getSource()))
            .toList();
    }

    /** Idempotent: 201 the first time, 200 if it was already solved. */
    @PostMapping("/solved/{slug}")
    @Transactional
    public ResponseEntity<Void> markSolved(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        Problem p = problems.findBySlug(slug).orElseThrow(() -> ApiException.notFound("problem"));
        int inserted = solved.insertIfAbsent(CurrentUser.id(jwt), p.getId(), Instant.now(),
            SolvedProblem.Source.MANUAL.name());
        if (inserted > 0) {
            scores.recompute(CurrentUser.id(jwt));
        }
        return ResponseEntity.status(inserted > 0 ? HttpStatus.CREATED : HttpStatus.OK).build();
    }

    @DeleteMapping("/solved/{slug}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void unmark(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        Problem p = problems.findBySlug(slug).orElseThrow(() -> ApiException.notFound("problem"));
        if (solved.deleteOne(CurrentUser.id(jwt), p.getId()) > 0) {
            scores.recompute(CurrentUser.id(jwt));
        }
    }

    /** Links (or, with a blank username, unlinks) a LeetCode account for syncing. */
    @PutMapping("/leetcode")
    @Transactional
    public Profile linkLeetCode(@Valid @RequestBody LeetCodeLink body, @AuthenticationPrincipal Jwt jwt) {
        long id = CurrentUser.id(jwt);
        String name = body.username() == null || body.username().isBlank() ? null : body.username().trim();
        sync.link(id, name);
        audit.record(SecurityEventType.LEETCODE_LINKED, id, null,
            name == null ? Map.of("unlinked", true) : Map.of("leetcodeUsername", name));
        return me(jwt);
    }

    /** Confirms the linked LeetCode account is the user's: 409 until its "About me" shows the code. */
    @PostMapping("/leetcode/verify")
    public Profile verifyLeetCode(@AuthenticationPrincipal Jwt jwt) {
        sync.confirmOwnership(CurrentUser.id(jwt));
        return users.findById(CurrentUser.id(jwt)).map(u -> me(jwt)).orElseThrow();
    }

    public record SyncQueued(long jobId, String status) {
    }

    /** Queues a LeetCode sync (202). Poll GET /api/jobs/{jobId}, or watch syncStatus on GET /api/me. */
    @PostMapping("/sync")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public SyncQueued syncNow(@AuthenticationPrincipal Jwt jwt) {
        return new SyncQueued(sync.enqueue(CurrentUser.id(jwt)), "QUEUED");
    }

    private AppUser user(Jwt jwt) {
        return users.findById(CurrentUser.id(jwt)).orElseThrow(() -> ApiException.notFound("user"));
    }
}
