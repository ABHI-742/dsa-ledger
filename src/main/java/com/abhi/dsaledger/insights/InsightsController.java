package com.abhi.dsaledger.insights;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import com.abhi.dsaledger.ai.LlmClient;
import com.abhi.dsaledger.auth.CurrentUser;
import com.abhi.dsaledger.insights.InsightsCalculator.ProblemFacts;
import com.abhi.dsaledger.insights.InsightsCalculator.Report;
import com.abhi.dsaledger.insights.InsightsCalculator.Solve;
import com.abhi.dsaledger.problem.ProblemRepository;
import com.abhi.dsaledger.progress.SolvedProblemRepository;
import com.abhi.dsaledger.rag.LectureRepository;
import com.abhi.dsaledger.web.WebUrls;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InsightsController {

    public record LectureSuggestion(long id, String title, String videoUrl, List<String> topics) {
    }

    /** narrative is null unless asked for and an LLM is configured. */
    public record InsightsView(Report report, List<LectureSuggestion> lectures, String narrative,
                               String narrativeProvider) {
    }

    private static final Logger log = LoggerFactory.getLogger(InsightsController.class);
    private static final String SYSTEM = """
        You are a supportive DSA practice coach. Given a learner's progress report as JSON, write 3-5 short
        sentences: what is going well, the weakest topics, and a concrete plan for the next few days that
        uses the suggested problems. Do not invent numbers that are not in the report.""";

    private final ProblemRepository problems;
    private final SolvedProblemRepository solved;
    private final LectureRepository lectures;
    private final LlmClient llm;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;

    public InsightsController(ProblemRepository problems, SolvedProblemRepository solved, LectureRepository lectures,
                              LlmClient llm, TransactionTemplate tx,
                              ObjectMapper json) {
        this.problems = problems;
        this.solved = solved;
        this.lectures = lectures;
        this.llm = llm;
        this.tx = tx;
        this.json = json;
        this.clock = Clock.systemUTC();
    }

    @GetMapping("/api/me/insights")
    public InsightsView insights(@RequestParam(defaultValue = "false") boolean narrative,
                                 @AuthenticationPrincipal Jwt jwt) {
        long userId = CurrentUser.id(jwt);
        InsightsView base = tx.execute(s -> {
            List<ProblemFacts> catalog = problems.findAll().stream()
                .map(p -> new ProblemFacts(p.getId(), p.getSlug(), p.getTitle(), p.getDifficulty(),
                    Set.copyOf(p.getTopics())))
                .toList();
            List<Solve> solves = solved.findAllForUser(userId).stream()
                .map(x -> new Solve(x.getId().getProblemId(), x.getSolvedAt()))
                .toList();
            Report report = InsightsCalculator.calculate(catalog, solves, LocalDate.now(clock));
            List<LectureSuggestion> lectureSuggestions = report.weakestTopics().isEmpty() ? List.of()
                : lectures.findByAnyTopic(report.weakestTopics()).stream().limit(5)
                    .map(l -> new LectureSuggestion(l.getId(), l.getTitle(), WebUrls.orNull(l.getVideoUrl()),
                        l.getTopics().stream().sorted().collect(Collectors.toList())))
                    .toList();
            return new InsightsView(report, lectureSuggestions, null, null);
        });
        if (!narrative || !llm.enabled()) {
            return base;
        }
        // The LLM call happens outside the transaction; if it fails the deterministic report still goes out.
        try {
            String text = llm.complete(SYSTEM, json.writeValueAsString(base.report()));
            return new InsightsView(base.report(), base.lectures(), text, llm.name());
        } catch (Exception e) {
            log.warn("Narrative generation failed: {}", e.getMessage());
            return base;
        }
    }
}
