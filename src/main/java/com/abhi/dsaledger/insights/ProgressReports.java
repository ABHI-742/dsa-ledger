package com.abhi.dsaledger.insights;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

import com.abhi.dsaledger.insights.InsightsCalculator.ProblemFacts;
import com.abhi.dsaledger.insights.InsightsCalculator.Report;
import com.abhi.dsaledger.insights.InsightsCalculator.Solve;
import com.abhi.dsaledger.problem.ProblemRepository;
import com.abhi.dsaledger.progress.SolvedProblemRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * A user's progress report (coverage, streaks, weakest topics, next problems), from the catalog and their solves.
 * Days and streaks follow the user's time zone.
 */
@Component
public class ProgressReports {

    private final ProblemRepository problems;
    private final SolvedProblemRepository solved;
    private final UserTimeZones zones;
    private final Clock clock;

    public ProgressReports(ProblemRepository problems, SolvedProblemRepository solved, UserTimeZones zones,
                           Clock clock) {
        this.clock = clock;
        this.problems = problems;
        this.solved = solved;
        this.zones = zones;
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
        ZoneId zone = zones.of(userId);
        return InsightsCalculator.calculate(catalog, solves, LocalDate.now(clock.withZone(zone)), zone);
    }
}
