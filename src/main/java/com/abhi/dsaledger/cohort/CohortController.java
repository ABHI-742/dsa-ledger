package com.abhi.dsaledger.cohort;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.List;

import com.abhi.dsaledger.auth.CurrentUser;
import com.abhi.dsaledger.leaderboard.LeaderboardService;
import com.abhi.dsaledger.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Study groups (a class, a batch, a group of friends) with their own leaderboard. Joining needs the code. */
@RestController
@RequestMapping("/api/cohorts")
public class CohortController {

    public record CreateCohort(@NotBlank @Size(max = 80) String name) {
    }

    public record JoinCohort(@NotBlank @Size(max = 12) String code) {
    }

    /** The join code is shown to members only, which is everyone who can see a cohort. */
    public record CohortView(long id, String name, String joinCode, boolean owner, long members, Instant createdAt) {
    }

    // No 0/O or 1/I/L, so codes survive being read out loud.
    private static final char[] ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final CohortRepository cohorts;
    private final LeaderboardService leaderboard;

    public CohortController(CohortRepository cohorts, LeaderboardService leaderboard) {
        this.cohorts = cohorts;
        this.leaderboard = leaderboard;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public CohortView create(@Valid @RequestBody CreateCohort body, @AuthenticationPrincipal Jwt jwt) {
        long me = CurrentUser.id(jwt);
        String code;
        do {
            code = newCode();
        } while (cohorts.existsByJoinCode(code));
        Cohort c = cohorts.save(new Cohort(body.name().trim(), code, me));
        cohorts.addMember(c.getId(), me);
        return view(c, me);
    }

    @GetMapping
    @Transactional(readOnly = true)
    public List<CohortView> mine(@AuthenticationPrincipal Jwt jwt) {
        long me = CurrentUser.id(jwt);
        List<Cohort> mine = cohorts.findForMember(me);
        if (mine.isEmpty()) {
            return List.of();
        }
        java.util.Map<Long, Long> counts = new java.util.HashMap<>();
        cohorts.memberCounts(mine.stream().map(Cohort::getId).toList())
            .forEach(r -> counts.put(((Number) r[0]).longValue(), ((Number) r[1]).longValue()));
        return mine.stream().map(c -> new CohortView(c.getId(), c.getName(), c.getJoinCode(), c.getOwnerId() == me,
            counts.getOrDefault(c.getId(), 0L), c.getCreatedAt())).toList();
    }

    @PostMapping("/join")
    @Transactional
    public CohortView join(@Valid @RequestBody JoinCohort body, @AuthenticationPrincipal Jwt jwt) {
        long me = CurrentUser.id(jwt);
        Cohort c = cohorts.findByJoinCode(body.code().trim().toUpperCase())
            .orElseThrow(() -> ApiException.notFound("cohort"));
        cohorts.addMember(c.getId(), me); // no-op when already a member
        return view(c, me);
    }

    @DeleteMapping("/{id}/members/me")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void leave(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        long me = CurrentUser.id(jwt);
        Cohort c = cohorts.lockById(id).filter(x -> cohorts.isMember(id, me))
            .orElseThrow(() -> ApiException.notFound("cohort")); // 404 for non-members, as elsewhere
        long members = cohorts.memberCount(id);
        if (c.getOwnerId() == me && members > 1) {
            throw ApiException.conflict("the owner cannot leave while others are members; delete the cohort instead");
        }
        if (members <= 1) {
            cohorts.delete(c); // the last member out: nothing is left to keep
        } else {
            cohorts.removeMember(id, me);
        }
    }

    /** The owner removes the cohort and its member list; members' own progress is untouched. */
    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void delete(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        Cohort c = cohorts.lockById(id).filter(x -> x.getOwnerId() == CurrentUser.id(jwt))
            .orElseThrow(() -> ApiException.notFound("cohort"));
        cohorts.delete(c);
    }

    @GetMapping("/{id}/leaderboard")
    @Transactional(readOnly = true)
    public List<LeaderboardService.Entry> leaderboard(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        // 404 rather than 403 so non-members cannot probe which cohort IDs exist.
        if (!cohorts.isMember(id, CurrentUser.id(jwt))) {
            throw ApiException.notFound("cohort");
        }
        return leaderboard.cohort(id, 200);
    }

    private CohortView view(Cohort c, long me) {
        return new CohortView(c.getId(), c.getName(), c.getJoinCode(), c.getOwnerId() == me,
            cohorts.memberCount(c.getId()), c.getCreatedAt());
    }

    private static String newCode() {
        char[] code = new char[8];
        for (int i = 0; i < code.length; i++) {
            code[i] = ALPHABET[RANDOM.nextInt(ALPHABET.length)];
        }
        return new String(code);
    }
}
