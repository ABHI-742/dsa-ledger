package com.abhi.dsaledger.insights;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.stream.Collectors;

import com.abhi.dsaledger.ai.LlmClient;
import com.abhi.dsaledger.auth.CurrentUser;
import com.abhi.dsaledger.insights.InsightsCalculator.Report;
import com.abhi.dsaledger.rag.LectureRepository;
import com.abhi.dsaledger.web.WebUrls;
import tools.jackson.databind.ObjectMapper;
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

    public record LectureSuggestion(long id, String title, @Nullable String videoUrl, List<String> topics) {
    }

    /** narrative is null unless asked for and an LLM is configured. */
    public record InsightsView(Report report, List<LectureSuggestion> lectures, @Nullable String narrative,
                               @Nullable String narrativeProvider) {
    }

    private static final Logger log = LoggerFactory.getLogger(InsightsController.class);
    private static final String SYSTEM = """
        You are a supportive DSA practice coach. Given a learner's progress report as JSON, write 3-5 short
        sentences: what is going well, the weakest topics, and a concrete plan for the next few days that
        uses the suggested problems. Do not invent numbers that are not in the report.""";

    private final ProgressReports reports;
    private final LectureRepository lectures;
    private final LlmClient llm;
    private final TransactionTemplate tx;
    private final ObjectMapper json;

    private final com.abhi.dsaledger.usage.LlmUsage usage;

    public InsightsController(ProgressReports reports, LectureRepository lectures, LlmClient llm,
                              TransactionTemplate tx, ObjectMapper json, com.abhi.dsaledger.usage.LlmUsage usage) {
        this.usage = usage;
        this.reports = reports;
        this.lectures = lectures;
        this.llm = llm;
        this.tx = tx;
        this.json = json;
    }

    @GetMapping("/api/me/insights")
    public InsightsView insights(@RequestParam(defaultValue = "false") boolean narrative,
                                 @AuthenticationPrincipal Jwt jwt) {
        long userId = CurrentUser.id(jwt);
        InsightsView base = tx.execute(s -> {
            Report report = reports.forUser(userId);
            List<LectureSuggestion> lectureSuggestions = report.weakestTopics().isEmpty() ? List.of()
                : lectures.findByAnyTopic(report.weakestTopics()).stream().limit(5)
                    .map(l -> new LectureSuggestion(l.getId(), l.getTitle(), WebUrls.orNull(l.getVideoUrl()),
                        l.getTopics().stream().sorted().collect(Collectors.toList())))
                    .toList();
            return new InsightsView(report, lectureSuggestions, null, null);
        });
        if (!narrative || !llm.enabled() || !usage.allows(userId)) {
            return base;
        }
        // The LLM call happens outside the transaction; if it fails the deterministic report still goes out.
        try (var scope = usage.scope(userId, "insights")) {
            String text = llm.complete(SYSTEM, json.writeValueAsString(base.report()));
            return new InsightsView(base.report(), base.lectures(), text, llm.name());
        } catch (Exception e) {
            log.warn("Narrative generation failed: {}", e.getMessage());
            return base;
        }
    }
}
