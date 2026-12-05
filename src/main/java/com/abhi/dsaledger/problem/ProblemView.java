package com.abhi.dsaledger.problem;

import java.util.List;

import com.abhi.dsaledger.web.WebUrls;

public record ProblemView(long id, String slug, String title, Problem.Difficulty difficulty, String url,
                          List<String> topics, Boolean solved) {

    public static ProblemView of(Problem p, Boolean solved) {
        return new ProblemView(p.getId(), p.getSlug(), p.getTitle(), p.getDifficulty(), WebUrls.orNull(p.getUrl()),
            p.getTopics().stream().sorted().toList(), solved);
    }
}
