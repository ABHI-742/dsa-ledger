package com.abhi.dsaledger.agent;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.abhi.dsaledger.review.ReviewService;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

/** The asking user's review queue and retention. Notes are deliberately left out: they never go to the model. */
@Component
public class MyReviewsTool implements AgentTool {

    private final ReviewService reviews;

    public MyReviewsTool(ReviewService reviews) {
        this.reviews = reviews;
    }

    @Override
    public String name() {
        return "get_my_reviews";
    }

    @Override
    public String description() {
        return "The user's spaced-repetition reviews: problems due today (most overdue first) and, per topic, "
            + "how often reviewed problems were remembered.";
    }

    @Override
    public Map<String, Object> inputSchema() {
        return ToolArgs.schema(Map.of(), List.of());
    }

    @Override
    public boolean personal() {
        return true;
    }

    @Override
    public Object run(JsonNode input, ToolContext ctx) {
        ToolArgs.object(input, Set.of());
        return Map.of("due", reviews.due(ctx.userId(), 10), "summary", reviews.summary(ctx.userId()));
    }
}
