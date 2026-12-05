package com.abhi.dsaledger.rag;

import java.time.Instant;
import java.util.List;
import java.util.stream.Collectors;

import com.abhi.dsaledger.web.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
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
        @Size(max = 300) String videoUrl,
        @NotNull @Size(max = 10) List<@NotBlank @Size(max = 40) String> topics,
        @NotBlank @Size(max = 2_000_000) String transcript) {
    }

    public record AskRequest(
        @NotBlank @Size(max = 500) String question,
        Long lectureId,
        @Min(1) @Max(10) Integer topK) {
    }

    public record LectureView(long id, String title, String videoUrl, List<String> topics, String status,
                              String embeddingModel, int chunks, String error, Instant createdAt) {
    }

    private final LectureService service;
    private final LectureRepository lectures;
    private final ChunkStore chunks;

    public LectureController(LectureService service, LectureRepository lectures, ChunkStore chunks) {
        this.service = service;
        this.lectures = lectures;
        this.chunks = chunks;
    }

    /**
     * Admin: add a lecture from its WebVTT / SRT / plain-text transcript. Returns 202 at once; a background
     * job embeds it, and GET /api/jobs/{jobId} or the lecture's status shows when it is READY.
     */
    @PostMapping("/api/admin/lectures")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public LectureService.Submitted ingest(@Valid @RequestBody IngestRequest req) {
        return service.submit(req.title().trim(), req.videoUrl(),
            req.topics().stream().map(t -> t.trim().toLowerCase()).collect(Collectors.toSet()), req.transcript());
    }

    /** Admin: re-embed every lecture indexed with a different model than the current one. */
    @PostMapping("/api/admin/lectures/reindex")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public LectureService.Reindex reindex() {
        return service.reindexStale();
    }

    @DeleteMapping("/api/admin/lectures/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable long id) {
        if (!lectures.existsById(id)) {
            throw ApiException.notFound("lecture");
        }
        lectures.deleteById(id);
    }

    @GetMapping("/api/lectures")
    @Transactional(readOnly = true)
    public List<LectureView> list() {
        return lectures.findAll(Sort.by("id")).stream()
            .map(l -> new LectureView(l.getId(), l.getTitle(), l.getVideoUrl(),
                l.getTopics().stream().sorted().toList(), l.getStatus().name(), l.getEmbeddingModel(),
                chunks.countForLecture(l.getId()), l.getError(), l.getCreatedAt()))
            .toList();
    }

    @PostMapping("/api/lectures/ask")
    public LectureService.Answer ask(@Valid @RequestBody AskRequest req) {
        return service.ask(req.question().trim(), req.lectureId(), req.topK());
    }
}
