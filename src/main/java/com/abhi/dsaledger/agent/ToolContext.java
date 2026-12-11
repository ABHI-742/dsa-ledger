package com.abhi.dsaledger.agent;

import java.util.ArrayList;
import java.util.List;

import com.abhi.dsaledger.rag.LectureService.Source;

/**
 * Per-question state shared by the tools: who is asking, and every passage retrieved so far. Passages are numbered
 * across all searches ([S1], [S2], ... in the order they were first found), so citations in the final answer
 * point at one list.
 */
public final class ToolContext {

    private final long userId;
    private final Long lectureId;
    private final int topK;
    private final List<Source> sources = new ArrayList<>();

    public ToolContext(long userId, Long lectureId, int topK) {
        this.userId = userId;
        this.lectureId = lectureId;
        this.topK = topK;
    }

    public long userId() {
        return userId;
    }

    /** The lecture the question was limited to, or null. */
    public Long lectureId() {
        return lectureId;
    }

    public int topK() {
        return topK;
    }

    /** Adds passages, numbering new ones after those already found; one found again keeps its number. */
    public List<Source> add(List<Source> found) {
        List<Source> numbered = new ArrayList<>(found.size());
        for (Source s : found) {
            Source known = sources.stream()
                .filter(x -> x.lectureId() == s.lectureId() && x.startSeconds() == s.startSeconds()
                    && x.excerpt().equals(s.excerpt()))
                .findFirst().orElse(null);
            if (known == null) {
                known = renumber(s, sources.size() + 1);
                sources.add(known);
            }
            numbered.add(known);
        }
        return numbered;
    }

    public List<Source> sources() {
        return List.copyOf(sources);
    }

    private static Source renumber(Source s, int n) {
        return new Source(n, s.lectureId(), s.title(), s.startSeconds(), s.timestamp(), s.link(), s.score(),
            s.similarity(), s.vectorRank(), s.textRank(), s.rerankScore(), s.excerpt());
    }
}
