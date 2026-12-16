package com.abhi.dsaledger.sync;

import org.jspecify.annotations.Nullable;

import com.abhi.dsaledger.jobs.Job;
import com.abhi.dsaledger.jobs.JobHandler;
import com.abhi.dsaledger.web.ApiException;
import tools.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

/**
 * Job "leetcode-sync" {userId}. Idempotent: solves are inserted with ON CONFLICT DO NOTHING, so a re-run
 * after a crash records nothing twice. LeetCode saying the user does not exist, or the account having been
 * unlinked meanwhile, is permanent (no retry); network and server errors are retried with backoff.
 */
@Component
public class LeetCodeSyncJob implements JobHandler {

    public static final String TYPE = "leetcode-sync";

    private final LeetCodeSyncService sync;

    public LeetCodeSyncJob(LeetCodeSyncService sync) {
        this.sync = sync;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Object handle(JsonNode payload, Context ctx) {
        long userId = payload.path("userId").asLong();
        try {
            return sync.syncUser(userId);
        } catch (ApiException e) {
            throw new Job.PermanentFailure(e.getMessage(), e);
        } catch (LeetCodeClient.LeetCodeException e) {
            if (!e.retryable()) {
                throw new Job.PermanentFailure(e.getMessage(), e);
            }
            if (!ctx.lastAttempt()) {
                sync.markRetrying(userId, e.getMessage());
            }
            throw e;
        }
    }

    @Override
    public void onDead(JsonNode payload, @Nullable String error) {
        sync.markFailed(payload.path("userId").asLong(), error);
    }
}
