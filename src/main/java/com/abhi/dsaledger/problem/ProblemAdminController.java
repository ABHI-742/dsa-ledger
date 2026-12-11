package com.abhi.dsaledger.problem;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.audit.SecurityEventType;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.abhi.dsaledger.leaderboard.ScoreService;
import com.abhi.dsaledger.web.ApiException;
import com.abhi.dsaledger.web.WebUrl;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/problems")
public class ProblemAdminController {

    public record ProblemInput(
        @NotBlank @Size(max = 120) @Pattern(regexp = "[a-z0-9-]+") String slug,
        @NotBlank @Size(max = 200) String title,
        @NotNull Problem.Difficulty difficulty,
        @Size(max = 300) @WebUrl String url,
        @NotNull @Size(min = 1, max = 10) List<@NotBlank @Size(max = 40) String> topics) {

        /** Trimmed before validation, as lecture and cohort titles are. */
        public ProblemInput {
            title = title == null ? null : title.trim();
        }
    }

    public record ImportResult(int created, int updated) {
    }

    private final ProblemRepository problems;
    private final ScoreService scores;
    private final SecurityAudit audit;

    public ProblemAdminController(ProblemRepository problems, ScoreService scores, SecurityAudit audit) {
        this.problems = problems;
        this.scores = scores;
        this.audit = audit;
    }

    /** Upserts by slug, so the same file can be imported again after edits. */
    @PostMapping("/import")
    @PreAuthorize("hasAuthority('problems:write')")
    @Transactional
    public ImportResult importProblems(@AuthenticationPrincipal Jwt jwt,
                                       @RequestBody @Size(min = 1, max = 1000) List<@NotNull @Valid ProblemInput> input) {
        long distinct = input.stream().map(ProblemInput::slug).distinct().count();
        if (distinct != input.size()) {
            throw ApiException.badRequest("duplicate slugs in import");
        }
        var existing = problems.findBySlugIn(input.stream().map(ProblemInput::slug).toList()).stream()
            .collect(Collectors.toMap(Problem::getSlug, Function.identity()));
        int created = 0;
        int updated = 0;
        for (ProblemInput in : input) {
            Set<String> topics = in.topics().stream().map(t -> t.trim().toLowerCase()).collect(Collectors.toSet());
            Problem p = existing.get(in.slug());
            if (p == null) {
                problems.save(new Problem(in.slug(), in.title(), in.difficulty(), in.url(), topics));
                created++;
            } else {
                p.update(in.title(), in.difficulty(), in.url(), topics);
                updated++;
            }
        }
        // A difficulty change moves scores. Flush first: the recompute is SQL and must see the JPA updates.
        problems.flush();
        scores.recomputeAll();
        audit.recordStaffAction(SecurityEventType.PROBLEMS_IMPORTED, jwt, Map.of("created", created, "updated", updated));
        return new ImportResult(created, updated);
    }

    @DeleteMapping("/{slug}")
    @PreAuthorize("hasAuthority('problems:write')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void delete(@AuthenticationPrincipal Jwt jwt, @PathVariable String slug) {
        Problem p = problems.findBySlug(slug).orElseThrow(() -> ApiException.notFound("problem"));
        problems.delete(p);
        problems.flush();
        scores.recomputeAll();
        audit.recordStaffAction(SecurityEventType.PROBLEM_DELETED, jwt, Map.of("problem", slug));
    }
}
