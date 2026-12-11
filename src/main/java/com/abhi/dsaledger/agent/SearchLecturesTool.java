package com.abhi.dsaledger.agent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.abhi.dsaledger.rag.Confidence;
import com.abhi.dsaledger.rag.LectureService;
import com.abhi.dsaledger.rag.LectureService.Source;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

/** Hybrid search over lecture transcripts, the same retrieval the one-shot answer uses. */
@Component
public class SearchLecturesTool implements AgentTool {

    private final LectureService lectures;

    public SearchLecturesTool(LectureService lectures) {
        this.lectures = lectures;
    }

    @Override
    public String name() {
        return "search_lectures";
    }

    @Override
    public String description() {
        return "Search the lecture transcripts. Returns numbered passages [S#] with lecture title and timestamp. "
            + "Use short, specific queries; search again with different words if the first results miss.";
    }

    @Override
    public Map<String, Object> inputSchema() {
        return ToolArgs.schema(Map.of(
            "query", Map.of("type", "string", "maxLength", 300, "description", "what to look for"),
            "lecture_id", Map.of("type", "integer", "description", "only this lecture (from list_lectures)"),
            "top_k", Map.of("type", "integer", "minimum", 1, "maximum", 8, "description", "passages to return")),
            List.of("query"));
    }

    @Override
    public boolean personal() {
        return false;
    }

    @Override
    public Object run(JsonNode input, ToolContext ctx) {
        JsonNode in = ToolArgs.object(input, Set.of("query", "lecture_id", "top_k"));
        String query = ToolArgs.requiredString(in, "query", 300);
        Integer lectureId = ToolArgs.optionalInt(in, "lecture_id", 1, Integer.MAX_VALUE);
        Integer topK = ToolArgs.optionalInt(in, "top_k", 1, 8);
        Long scope = ctx.lectureId();
        if (scope != null && lectureId != null && scope.longValue() != lectureId) {
            throw new ToolArgs.Invalid("this question is limited to lecture " + scope);
        }
        Long target = scope != null ? scope : lectureId == null ? null : lectureId.longValue();
        int k = lectures.checkQuestion(query, target, topK == null ? ctx.topK() : topK);
        List<Source> found = ctx.add(lectures.search(query, target, k));
        if (found.isEmpty()) {
            return Map.of("passages", List.of(), "note", "no passage matched; try other words");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("passages", found.stream().map(s -> {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("source", "S" + s.n());
            p.put("lecture", s.title());
            p.put("lecture_id", s.lectureId());
            p.put("at", s.timestamp());
            if (s.rerankScore() != null) {
                // The reranker's probability that this passage answers the query.
                p.put("relevance", Math.round(1000 / (1 + Math.exp(-s.rerankScore()))) / 1000.0);
            }
            p.put("text", s.excerpt());
            return p;
        }).toList());
        Confidence confidence = Confidence.ofSources(found);
        if ("low".equals(confidence.level())) {
            result.put("note", "none of these passages looks relevant; try other words, or say the lectures do not "
                + "cover it");
        }
        return result;
    }
}
