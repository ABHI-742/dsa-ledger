package com.abhi.dsaledger.rag;

import org.jspecify.annotations.Nullable;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import com.abhi.dsaledger.agent.LectureAgent;
import com.abhi.dsaledger.audit.SecurityAudit;
import com.abhi.dsaledger.auth.CurrentUser;
import com.abhi.dsaledger.audit.SecurityEventType;
import java.util.Map;
import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

import com.abhi.dsaledger.web.WebUrl;
import com.abhi.dsaledger.web.WebUrls;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class LectureController {

    public record IngestRequest(
        @NotBlank @Size(max = 200) String title,
        @Size(max = 300) @WebUrl String videoUrl,
        @NotNull @Size(max = 10) List<@NotBlank @Size(max = 40) String> topics,
        @NotBlank @Size(max = 2_000_000) String transcript) {
    }

    public record AskRequest(
        @NotBlank @Size(max = 500) String question,
        @Positive Long lectureId,
        @Min(1) @Max(10) Integer topK) {
    }

    public record LectureView(long id, String title, @Nullable String videoUrl, List<String> topics, String status,
                              String embeddingModel, int chunks, @Nullable String error, Instant createdAt) {
    }

    private final LectureService service;
    private final LectureRepository lectures;
    private final ChunkStore chunks;
    private final SecurityAudit audit;
    private final LectureAgent agent;
    private final com.abhi.dsaledger.ai.LlmClient llm;
    private final com.abhi.dsaledger.usage.LlmUsage usage;

    /** The answer's {@code fallback} when the caller's daily model budget is spent. */
    public static final String DAILY_BUDGET_REACHED = "daily_ai_budget_reached";

    public LectureController(LectureService service, LectureRepository lectures, ChunkStore chunks,
                             SecurityAudit audit, LectureAgent agent,
                             com.abhi.dsaledger.ai.LlmClient llm, com.abhi.dsaledger.usage.LlmUsage usage) {
        this.llm = llm;
        this.usage = usage;
        this.service = service;
        this.lectures = lectures;
        this.chunks = chunks;
        this.audit = audit;
        this.agent = agent;
    }

    /**
     * Add a lecture from its WebVTT / SRT / plain-text transcript. Returns 202 at once; a background
     * job embeds it, and GET /api/jobs/{jobId} or the lecture's status shows when it is READY.
     */
    @PostMapping("/api/admin/lectures")
    @PreAuthorize("hasAuthority('lectures:write')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public LectureService.Submitted ingest(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody IngestRequest req) {
        LectureService.Submitted submitted = service.submit(req.title().trim(), req.videoUrl(),
            req.topics().stream().map(t -> t.trim().toLowerCase()).collect(Collectors.toSet()), req.transcript(),
            CurrentUser.id(jwt));
        audit.recordStaffAction(SecurityEventType.LECTURE_ADDED, jwt, Map.of("title", req.title().trim()));
        return submitted;
    }

    /** Re-embed every lecture indexed with a different model than the current one. */
    @PostMapping("/api/admin/lectures/reindex")
    @PreAuthorize("hasAuthority('lectures:write')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public LectureService.Reindex reindex(@AuthenticationPrincipal Jwt jwt) {
        LectureService.Reindex r = service.reindexStale(CurrentUser.id(jwt));
        audit.recordStaffAction(SecurityEventType.LECTURES_REINDEXED, jwt, Map.of());
        return r;
    }

    @DeleteMapping("/api/admin/lectures/{id}")
    @PreAuthorize("hasAuthority('lectures:write')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        service.delete(id);
        audit.recordStaffAction(SecurityEventType.LECTURE_DELETED, jwt, Map.of("lecture", id));
    }

    @GetMapping("/api/lectures")
    @Transactional(readOnly = true)
    public List<LectureView> list() {
        return lectures.findAll(Sort.by("id")).stream()
            .map(l -> new LectureView(l.getId(), l.getTitle(), WebUrls.orNull(l.getVideoUrl()),
                l.getTopics().stream().sorted().toList(), l.getStatus().name(), l.getEmbeddingModel(),
                chunks.countForLecture(l.getId()), l.getError(), l.getCreatedAt()))
            .toList();
    }

    /**
     * Answers a question about the lectures. With an LLM that supports tools the assistant looks things up itself
     * (see {@link LectureAgent}); otherwise one retrieval and at most one LLM call.
     */
    @PostMapping("/api/lectures/ask")
    public LectureService.Answer ask(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody AskRequest req) {
        String question = req.question().trim();
        long userId = CurrentUser.id(jwt);
        if (!llm.enabled()) {
            return service.ask(question, req.lectureId(), req.topK());
        }
        if (!usage.allows(userId)) {
            return service.askWithoutModel(question, req.lectureId(), req.topK(), DAILY_BUDGET_REACHED);
        }
        try (var scope = usage.scope(userId, agent.enabled() ? "agent" : "ask")) {
            return agent.enabled() ? agent.ask(question, req.lectureId(), req.topK(), userId)
                : service.ask(question, req.lectureId(), req.topK());
        }
    }
}
