package com.abhi.dsaledger.agent;

import java.util.List;
import java.util.Map;
import java.util.Set;

import com.abhi.dsaledger.rag.Lecture;
import com.abhi.dsaledger.rag.LectureRepository;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** The lectures that can be searched: id, title and topics. */
@Component
public class ListLecturesTool implements AgentTool {

    private final LectureRepository lectures;

    public ListLecturesTool(LectureRepository lectures) {
        this.lectures = lectures;
    }

    @Override
    public String name() {
        return "list_lectures";
    }

    @Override
    public String description() {
        return "List the indexed lectures with their ids and topics. Use it to find which lecture covers a topic "
            + "before searching inside it.";
    }

    @Override
    public Map<String, Object> inputSchema() {
        return ToolArgs.schema(Map.of(), List.of());
    }

    @Override
    public boolean personal() {
        return false;
    }

    @Override
    @Transactional(readOnly = true)
    public Object run(JsonNode input, ToolContext ctx) {
        ToolArgs.object(input, Set.of());
        return Map.of("lectures", lectures.findAll(Sort.by("id")).stream()
            .filter(l -> l.getStatus() == Lecture.Status.READY)
            .map(l -> Map.of("id", l.getId(), "title", l.getTitle(), "topics", l.getTopics().stream().sorted().toList()))
            .toList());
    }
}
