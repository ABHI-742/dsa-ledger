package com.abhi.dsaledger.insights;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import com.abhi.dsaledger.insights.InsightsCalculator.ProblemFacts;
import com.abhi.dsaledger.insights.InsightsCalculator.Report;
import com.abhi.dsaledger.insights.InsightsCalculator.Solve;
import com.abhi.dsaledger.problem.ProblemRepository;
import com.abhi.dsaledger.progress.SolvedProblemRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** A user's progress report (coverage, streaks, weakest topics, next problems), from the catalog and their solves. */
@Component
public class ProgressReports {

    private final ProblemRepository problems;
    private final SolvedProblemRepository solved;
    private final Clock clock = Clock.systemUTC();

    public ProgressReports(ProblemRepository problems, SolvedProblemRepository solved) {
        this.problems = problems;
        this.solved = solved;
    }

    @Transactional(readOnly = true)
    public Report forUser(long userId) {
        List<ProblemFacts> catalog = problems.findAll().stream()
            .map(p -> new ProblemFacts(p.getId(), p.getSlug(), p.getTitle(), p.getDifficulty(),
                Set.copyOf(p.getTopics())))
            .toList();
        List<Solve> solves = solved.findAllForUser(userId).stream()
            .map(x -> new Solve(x.getId().getProblemId(), x.getSolvedAt()))
            .toList();
        return InsightsCalculator.calculate(catalog, solves, LocalDate.now(clock));
    }
}
