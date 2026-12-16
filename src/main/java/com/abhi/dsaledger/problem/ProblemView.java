package com.abhi.dsaledger.problem;

import org.jspecify.annotations.Nullable;

import java.util.List;

import com.abhi.dsaledger.web.WebUrls;

public record ProblemView(long id, String slug, String title, Problem.Difficulty difficulty, @Nullable String url,
                          List<String> topics, @Nullable Boolean solved) {

    public static ProblemView of(Problem p, @Nullable Boolean solved) {
        return new ProblemView(p.getId(), p.getSlug(), p.getTitle(), p.getDifficulty(), WebUrls.orNull(p.getUrl()),
            p.getTopics().stream().sorted().toList(), solved);
    }
}
