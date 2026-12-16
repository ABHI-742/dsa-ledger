package com.abhi.dsaledger.mail;

import java.util.Map;

import com.abhi.dsaledger.jobs.JobHandler;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

/**
 * Job "account-email" {userId, kind}: how account emails were queued before notifications existed. Kept so jobs
 * queued by an older version during a rolling deploy still go out; each becomes a notification. Remove once no
 * such job can be pending.
 */
@Component
public class AccountEmailJob implements JobHandler {

    public static final String TYPE = "account-email";

    private final AccountEmails emails;

    public AccountEmailJob(AccountEmails emails) {
        this.emails = emails;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public Object handle(JsonNode payload, Context ctx) {
        AccountEmails.Kind kind;
        try {
            kind = AccountEmails.Kind.valueOf(payload.path("kind").asText());
        } catch (IllegalArgumentException e) {
            // Retrying cannot fix a payload: fail once, not once per attempt.
            throw new com.abhi.dsaledger.jobs.Job.PermanentFailure("unknown account email kind: "
                + payload.path("kind").asText());
        }
        emails.send(payload.path("userId").asLong(), kind);
        return Map.of("forwarded", kind.name());
    }
}
