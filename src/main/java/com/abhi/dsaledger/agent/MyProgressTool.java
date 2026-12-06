package com.abhi.dsaledger.agent;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.abhi.dsaledger.insights.ProgressReports;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

/** The asking user's own progress report; never anyone else's. */
@Component
public class MyProgressTool implements AgentTool {

    private final ProgressReports reports;

    public MyProgressTool(ProgressReports reports) {
        this.reports = reports;
    }

    @Override
    public String name() {
        return "get_my_progress";
    }

    @Override
    public String description() {
        return "The user's own practice progress: problems solved by difficulty, coverage per topic, weakest topics, "
            + "streaks, recently solved and suggested next problems.";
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
        return reports.forUser(ctx.userId());
    }
}
