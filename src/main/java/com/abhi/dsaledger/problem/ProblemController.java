package com.abhi.dsaledger.problem;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;

import com.abhi.dsaledger.auth.CurrentUser;
import com.abhi.dsaledger.progress.SolvedProblemRepository;
import com.abhi.dsaledger.web.ApiException;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ProblemController {

    public record PageView<T>(List<T> items, int page, int size, long total) {
    }

    private final ProblemRepository problems;
    private final SolvedProblemRepository solved;

    public ProblemController(ProblemRepository problems, SolvedProblemRepository solved) {
        this.problems = problems;
        this.solved = solved;
    }

    /** Catalog with optional filters. With a token, each item also says whether the caller solved it. */
    @GetMapping("/api/problems")
    @Transactional(readOnly = true)
    public PageView<ProblemView> list(@RequestParam(required = false) Problem.Difficulty difficulty,
                                      @RequestParam(required = false) @Size(max = 40) String topic,
                                      @RequestParam(required = false) @Size(max = 100) String q,
                                      @RequestParam(defaultValue = "0") @Min(0) int page,
                                      @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
                                      @AuthenticationPrincipal Jwt jwt) {
        Page<Problem> result = problems.findAll(filter(difficulty, topic, q),
            PageRequest.of(page, size, Sort.by("id")));
        Set<Long> mine = jwt == null ? Set.of()
            : solved.solvedProblemIds(CurrentUser.id(jwt), result.map(Problem::getId).toList());
        List<ProblemView> items = result.map(p -> ProblemView.of(p, jwt == null ? null : mine.contains(p.getId())))
            .toList();
        return new PageView<>(items, page, size, result.getTotalElements());
    }

    @GetMapping("/api/problems/{slug}")
    @Transactional(readOnly = true)
    public ProblemView get(@PathVariable String slug, @AuthenticationPrincipal Jwt jwt) {
        Problem p = problems.findBySlug(slug).orElseThrow(() -> ApiException.notFound("problem"));
        Boolean mine = jwt == null ? null
            : solved.solvedProblemIds(CurrentUser.id(jwt), List.of(p.getId())).contains(p.getId());
        return ProblemView.of(p, mine);
    }

    @GetMapping("/api/topics")
    public List<ProblemRepository.TopicCount> topics() {
        return problems.topicCounts();
    }

    public static Specification<Problem> filter(Problem.@Nullable Difficulty difficulty, @Nullable String topic,
                                                @Nullable String q) {
        return (root, query, cb) -> {
            Predicate p = cb.conjunction();
            if (difficulty != null) {
                p = cb.and(p, cb.equal(root.get("difficulty"), difficulty));
            }
            if (topic != null && !topic.isBlank()) {
                p = cb.and(p, cb.isMember(topic.trim().toLowerCase(), root.<Set<String>>get("topics")));
            }
            if (q != null && !q.isBlank()) {
                String like = "%" + q.trim().toLowerCase().replace("%", "\\%").replace("_", "\\_") + "%";
                p = cb.and(p, cb.like(cb.lower(root.get("title")), like, '\\'));
            }
            return p;
        };
    }
}
