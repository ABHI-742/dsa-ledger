package com.abhi.dsaledger.rag;

import com.abhi.dsaledger.jobs.Job;
import com.abhi.dsaledger.jobs.JobHandler;
import com.abhi.dsaledger.web.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

/**
 * Job "lecture-index" {lectureId}: chunk and embed a stored transcript. Idempotent, because
 * {@link LectureService#process} swaps the lecture's chunks in one transaction. Used for new lectures
 * and for re-indexing after the embedding model changes.
 */
@Component
public class LectureIndexJob implements JobHandler {

    public static final String TYPE = "lecture-index";

    private final LectureService lectures;

    public LectureIndexJob(LectureService lectures) {
        this.lectures = lectures;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Object handle(JsonNode payload, Context ctx) {
        try {
            return lectures.process(payload.path("lectureId").asLong());
        } catch (ApiException e) {
            throw new Job.PermanentFailure(e.getMessage(), e); // the lecture was deleted meanwhile
        }
    }

    @Override
    public void onDead(JsonNode payload, String error) {
        lectures.markFailed(payload.path("lectureId").asLong(), error);
    }
}
