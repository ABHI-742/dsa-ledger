package com.abhi.dsaledger.rag;

import org.jspecify.annotations.Nullable;

import java.util.Map;

import com.abhi.dsaledger.jobs.Job;
import com.abhi.dsaledger.jobs.JobHandler;
import com.abhi.dsaledger.notify.NotificationType;
import com.abhi.dsaledger.notify.Notifications;
import com.abhi.dsaledger.web.ApiException;
import tools.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

/**
 * Job "lecture-index" {lectureId, reindex, requestedBy}: chunk and embed a stored transcript. Idempotent, because
 * {@link LectureService#process} swaps the lecture's chunks in one transaction. Used for new lectures and for
 * re-indexing after the embedding model changes. The staff member in {@code requestedBy} is told when a new lecture
 * is ready, and when any indexing is given up on.
 */
@Component
public class LectureIndexJob implements JobHandler {

    public static final String TYPE = "lecture-index";

    private final LectureService lectures;
    private final LectureRepository repository;
    private final Notifications notifications;

    public LectureIndexJob(LectureService lectures, LectureRepository repository, Notifications notifications) {
        this.lectures = lectures;
        this.repository = repository;
        this.notifications = notifications;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Object handle(JsonNode payload, Context ctx) {
        long lectureId = payload.path("lectureId").asLong();
        LectureService.Processed processed;
        try {
            processed = lectures.process(lectureId);
        } catch (ApiException e) {
            throw new Job.PermanentFailure(e.getMessage(), e); // the lecture was deleted meanwhile
        }
        if (payload.hasNonNull("requestedBy") && !payload.path("reindex").asBoolean()) {
            notifications.queue(payload.path("requestedBy").asLong(), NotificationType.LECTURE_READY,
                Map.of("lectureId", lectureId, "title", title(lectureId), "chunks", processed.chunks()),
                Notifications.Key.once("lecture-ready:" + lectureId));
        }
        return processed;
    }

    @Override
    public void onDead(JsonNode payload, @Nullable String error) {
        long lectureId = payload.path("lectureId").asLong();
        lectures.markFailed(lectureId, error);
        if (payload.hasNonNull("requestedBy")) {
            notifications.queue(payload.path("requestedBy").asLong(), NotificationType.LECTURE_FAILED,
                Map.of("lectureId", lectureId, "title", title(lectureId), "error", String.valueOf(error),
                    "reindex", payload.path("reindex").asBoolean()));
        }
    }

    private String title(long lectureId) {
        return repository.findById(lectureId).map(Lecture::getTitle).orElse("lecture " + lectureId);
    }
}
