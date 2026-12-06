package com.abhi.dsaledger.agent;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.abhi.dsaledger.problem.Problem;
import com.abhi.dsaledger.problem.ProblemController;
import com.abhi.dsaledger.problem.ProblemRepository;
import com.abhi.dsaledger.progress.SolvedProblemRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Practice problems from the catalog, with whether the asking user has solved each. */
@Component
public class FindProblemsTool implements AgentTool {

    static final int SCAN = 200;
    private static final List<String> DIFFICULTIES = Arrays.stream(Problem.Difficulty.values()).map(Enum::name)
        .toList();

    private final ProblemRepository problems;
    private final SolvedProblemRepository solved;

    public FindProblemsTool(ProblemRepository problems, SolvedProblemRepository solved) {
        this.problems = problems;
        this.solved = solved;
    }

    @Override
    public String name() {
        return "find_problems";
    }

    @Override
    public String description() {
        return "Find practice problems in the catalog by topic (e.g. binary-search, graph), difficulty or title "
            + "words. Each result says whether the user has already solved it.";
    }

    @Override
    public Map<String, Object> inputSchema() {
        return ToolArgs.schema(Map.of(
            "topic", Map.of("type", "string", "maxLength", 40),
            "difficulty", Map.of("type", "string", "enum", DIFFICULTIES),
            "title_contains", Map.of("type", "string", "maxLength", 100),
            "unsolved_only", Map.of("type", "boolean"),
            "limit", Map.of("type", "integer", "minimum", 1, "maximum", 10)),
            List.of());
    }

    @Override
    public boolean personal() {
        return true;
    }

    @Override
    @Transactional(readOnly = true)
    public Object run(JsonNode input, ToolContext ctx) {
        JsonNode in = ToolArgs.object(input, Set.of("topic", "difficulty", "title_contains", "unsolved_only",
            "limit"));
        String topic = ToolArgs.optionalString(in, "topic", 40);
        String difficulty = ToolArgs.optionalEnum(in, "difficulty", DIFFICULTIES);
        String title = ToolArgs.optionalString(in, "title_contains", 100);
        boolean unsolvedOnly = ToolArgs.optionalBoolean(in, "unsolved_only");
        Integer limit = ToolArgs.optionalInt(in, "limit", 1, 10);

        List<Problem> candidates = problems.findAll(
            ProblemController.filter(difficulty == null ? null : Problem.Difficulty.valueOf(difficulty), topic, title),
            PageRequest.of(0, SCAN, Sort.by("id"))).getContent();
        Set<Long> mine = solved.solvedProblemIds(ctx.userId(), candidates.stream().map(Problem::getId).toList());
        List<Map<String, Object>> out = candidates.stream()
            .filter(p -> !unsolvedOnly || !mine.contains(p.getId()))
            .limit(limit == null ? 5 : limit)
            .map(p -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("slug", p.getSlug());
                m.put("title", p.getTitle());
                m.put("difficulty", p.getDifficulty().name());
                m.put("topics", p.getTopics().stream().sorted().toList());
                m.put("solved", mine.contains(p.getId()));
                return m;
            })
            .toList();
        return Map.of("problems", out);
    }
}
