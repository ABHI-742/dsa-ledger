package com.abhi.dsaledger.problem;

import java.util.List;

public record ProblemView(long id, String slug, String title, Problem.Difficulty difficulty, String url,
                          List<String> topics, Boolean solved) {

    public static ProblemView of(Problem p, Boolean solved) {
        return new ProblemView(p.getId(), p.getSlug(), p.getTitle(), p.getDifficulty(), p.getUrl(),
            p.getTopics().stream().sorted().toList(), solved);
    }
}
