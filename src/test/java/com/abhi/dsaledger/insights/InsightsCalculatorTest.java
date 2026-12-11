package com.abhi.dsaledger.insights;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import com.abhi.dsaledger.insights.InsightsCalculator.Count;
import com.abhi.dsaledger.insights.InsightsCalculator.ProblemFacts;
import com.abhi.dsaledger.insights.InsightsCalculator.Report;
import com.abhi.dsaledger.insights.InsightsCalculator.Solve;
import com.abhi.dsaledger.insights.InsightsCalculator.Streaks;
import com.abhi.dsaledger.problem.Problem.Difficulty;
import org.junit.jupiter.api.Test;

class InsightsCalculatorTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 4);

    private static final List<ProblemFacts> CATALOG = List.of(
        new ProblemFacts(1, "a1", "Array One", Difficulty.EASY, Set.of("array")),
        new ProblemFacts(2, "a2", "Array Two", Difficulty.MEDIUM, Set.of("array")),
        new ProblemFacts(3, "g1", "Graph One", Difficulty.MEDIUM, Set.of("graph")),
        new ProblemFacts(4, "g2", "Graph Two", Difficulty.HARD, Set.of("graph")),
        new ProblemFacts(5, "g3", "Graph Three", Difficulty.EASY, Set.of("graph", "bfs")),
        new ProblemFacts(6, "d1", "DP One", Difficulty.HARD, Set.of("dp")),
        new ProblemFacts(7, "d2", "DP Two", Difficulty.MEDIUM, Set.of("dp")),
        new ProblemFacts(8, "s1", "Solo", Difficulty.EASY, Set.of("design")));

    private static Instant at(String date) {
        return Instant.parse(date + "T12:00:00Z");
    }

    @Test
    void countsScoreAndCoverage() {
        Report r = InsightsCalculator.calculate(CATALOG,
            List.of(new Solve(1, at("2026-12-01")), new Solve(2, at("2026-12-02")), new Solve(6, at("2026-12-03"))),
            TODAY);
        assertThat(r.solved()).isEqualTo(3);
        assertThat(r.catalogSize()).isEqualTo(8);
        assertThat(r.score()).isEqualTo(1 + 3 + 5);
        assertThat(r.byDifficulty()).containsEntry(Difficulty.EASY, new Count(1, 3))
            .containsEntry(Difficulty.MEDIUM, new Count(1, 3))
            .containsEntry(Difficulty.HARD, new Count(1, 2));
        assertThat(r.topics().get(0).topic()).isEqualTo("graph"); // 0/3, the biggest unsolved topic sorts first
        assertThat(r.topics()).anySatisfy(t -> {
            assertThat(t.topic()).isEqualTo("dp");
            assertThat(t.coverage()).isEqualTo(0.5);
        });
    }

    @Test
    void weakestTopicsSkipTinyAndFinishedTopicsAndDriveSuggestions() {
        Report r = InsightsCalculator.calculate(CATALOG,
            List.of(new Solve(1, at("2026-12-01")), new Solve(2, at("2026-12-02")), new Solve(6, at("2026-12-03"))),
            TODAY);
        // array is fully solved, design and bfs have one problem each: none of them is "weak".
        assertThat(r.weakestTopics()).containsExactly("graph", "dp");
        // Easiest unsolved problems from those topics first.
        assertThat(r.nextProblems()).extracting(InsightsCalculator.Suggestion::slug)
            .containsExactly("g3", "g1", "d2", "g2");
        assertThat(r.recentlySolved()).containsExactly("DP One", "Array Two", "Array One");
    }

    @Test
    void newUserGetsTheBiggestTopicsAndEasyProblems() {
        Report r = InsightsCalculator.calculate(CATALOG, List.of(), TODAY);
        assertThat(r.solved()).isZero();
        assertThat(r.weakestTopics()).containsExactly("graph", "array", "dp");
        assertThat(r.nextProblems().get(0).difficulty()).isEqualTo(Difficulty.EASY);
        assertThat(r.streaks()).isEqualTo(new Streaks(0, 0, 0));
    }

    @Test
    void solvesForUnknownProblemsAreIgnored() {
        Report r = InsightsCalculator.calculate(CATALOG, List.of(new Solve(99, at("2026-12-04"))), TODAY);
        assertThat(r.solved()).isZero();
    }

    @Test
    void streakCountsTodayOrYesterdayBackwards() {
        List<Solve> solves = List.of(
            new Solve(1, at("2026-11-20")), new Solve(2, at("2026-11-21")), new Solve(3, at("2026-11-22")),
            new Solve(4, at("2026-11-23")),
            new Solve(5, at("2026-12-02")), new Solve(6, at("2026-12-03")), new Solve(7, at("2026-12-03")));
        // Nothing today yet, but yesterday counts: Dec 2 and Dec 3.
        assertThat(InsightsCalculator.streaks(solves, TODAY)).isEqualTo(new Streaks(2, 4, 6));
        // Two days later the streak is broken.
        assertThat(InsightsCalculator.streaks(solves, TODAY.plusDays(2)).current()).isZero();
    }

    @Test
    void streakDaysAreUtcByDefault() {
        // 23:30 UTC on Dec 3 and 00:30 UTC on Dec 4 are two days.
        List<Solve> solves = List.of(new Solve(1, Instant.parse("2026-12-03T23:30:00Z")),
            new Solve(2, Instant.parse("2026-12-04T00:30:00Z")));
        assertThat(InsightsCalculator.streaks(solves, TODAY).current()).isEqualTo(2);
    }

    @Test
    void streakDaysFollowTheLearnersTimeZone() {
        // The same two solves are one evening in New York (18:30 and 19:30 on Dec 3): one day, not two.
        List<Solve> solves = List.of(new Solve(1, Instant.parse("2026-12-03T23:30:00Z")),
            new Solve(2, Instant.parse("2026-12-04T00:30:00Z")));
        ZoneId newYork = ZoneId.of("America/New_York");
        assertThat(InsightsCalculator.streaks(solves, LocalDate.of(2026, 12, 3), newYork))
            .isEqualTo(new Streaks(1, 1, 1));
        // And 01:00 in Kolkata on Dec 5 is still Dec 4 in UTC: a solve then extends a Dec 4 (UTC) streak only in UTC.
        List<Solve> late = List.of(new Solve(1, Instant.parse("2026-12-03T12:00:00Z")),
            new Solve(2, Instant.parse("2026-12-04T19:30:00Z")));
        ZoneId kolkata = ZoneId.of("Asia/Kolkata");
        assertThat(InsightsCalculator.streaks(late, LocalDate.of(2026, 12, 5), kolkata).current()).isEqualTo(1);
        assertThat(InsightsCalculator.streaks(late, LocalDate.of(2026, 12, 4), ZoneOffset.UTC).current()).isEqualTo(2);
    }

    @Test
    void timeZonesMustBeRegionNamesOrUtc() {
        assertThat(UserTimeZones.parse("Europe/Berlin")).contains(ZoneId.of("Europe/Berlin"));
        assertThat(UserTimeZones.parse("UTC")).isPresent();
        assertThat(UserTimeZones.parse("+05:30")).isEmpty();
        assertThat(UserTimeZones.parse("Mars/Olympus")).isEmpty();
        assertThat(UserTimeZones.parse("")).isEmpty();
        assertThat(UserTimeZones.parse(null)).isEmpty();
    }
}
