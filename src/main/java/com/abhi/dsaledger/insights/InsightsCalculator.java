package com.abhi.dsaledger.insights;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import com.abhi.dsaledger.problem.Problem.Difficulty;

/** Pure function from (catalog, solves, today) to a progress report. No I/O, so it is unit tested directly. */
public final class InsightsCalculator {

    public record ProblemFacts(long id, String slug, String title, Difficulty difficulty, Set<String> topics) {
    }

    public record Solve(long problemId, Instant solvedAt) {
    }

    public record Count(int solved, int total) {
    }

    public record TopicCoverage(String topic, int solved, int total, double coverage) {
    }

    public record Streaks(int current, int longest, int activeDaysLast30) {
    }

    public record Suggestion(String slug, String title, Difficulty difficulty, List<String> topics) {
    }

    public record Report(int solved, int catalogSize, int score, Map<Difficulty, Count> byDifficulty,
                         List<TopicCoverage> topics, List<String> weakestTopics, Streaks streaks,
                         List<String> recentlySolved, List<Suggestion> nextProblems) {
    }

    static final int WEAK_TOPICS = 3;
    static final int MIN_TOPIC_SIZE = 2;
    static final int SUGGESTIONS = 5;

    private InsightsCalculator() {
    }

    public static Report calculate(List<ProblemFacts> catalog, List<Solve> solves, LocalDate today) {
        return calculate(catalog, solves, today, ZoneOffset.UTC);
    }

    /** {@code today} and streak days are calendar days in {@code zone}, the learner's time zone. */
    public static Report calculate(List<ProblemFacts> catalog, List<Solve> solves, LocalDate today, ZoneId zone) {
        Map<Long, ProblemFacts> byId = new HashMap<>();
        catalog.forEach(p -> byId.put(p.id(), p));
        List<Solve> mine = solves.stream().filter(s -> byId.containsKey(s.problemId())).toList();
        Set<Long> solvedIds = new HashSet<>();
        mine.forEach(s -> solvedIds.add(s.problemId()));

        Map<Difficulty, Count> byDifficulty = new EnumMap<>(Difficulty.class);
        int score = 0;
        for (Difficulty d : Difficulty.values()) {
            int total = (int) catalog.stream().filter(p -> p.difficulty() == d).count();
            int solved = (int) catalog.stream().filter(p -> p.difficulty() == d && solvedIds.contains(p.id())).count();
            byDifficulty.put(d, new Count(solved, total));
            score += solved * d.points;
        }

        Map<String, int[]> topicCounts = new LinkedHashMap<>(); // [solved, total]
        for (ProblemFacts p : catalog) {
            for (String t : new TreeSet<>(p.topics())) {
                int[] c = topicCounts.computeIfAbsent(t, k -> new int[2]);
                c[1]++;
                if (solvedIds.contains(p.id())) {
                    c[0]++;
                }
            }
        }
        List<TopicCoverage> topics = topicCounts.entrySet().stream()
            .map(e -> new TopicCoverage(e.getKey(), e.getValue()[0], e.getValue()[1],
                Math.round(1000.0 * e.getValue()[0] / e.getValue()[1]) / 1000.0))
            .sorted(Comparator.comparingDouble(TopicCoverage::coverage)
                .thenComparing(TopicCoverage::total, Comparator.reverseOrder())
                .thenComparing(TopicCoverage::topic))
            .toList();

        // Weakest = lowest coverage among topics big enough to matter, ignoring fully solved topics;
        // ties go to the bigger topic, where practice pays off more.
        List<String> weakest = topics.stream()
            .filter(t -> t.total() >= MIN_TOPIC_SIZE && t.solved() < t.total())
            .limit(WEAK_TOPICS)
            .map(TopicCoverage::topic)
            .toList();

        List<Suggestion> next = catalog.stream()
            .filter(p -> !solvedIds.contains(p.id()))
            .filter(p -> p.topics().stream().anyMatch(weakest::contains))
            .sorted(Comparator.comparing(ProblemFacts::difficulty)
                .thenComparing(p -> -p.topics().stream().filter(weakest::contains).count())
                .thenComparing(ProblemFacts::id))
            .limit(SUGGESTIONS)
            .map(p -> new Suggestion(p.slug(), p.title(), p.difficulty(), p.topics().stream().sorted().toList()))
            .toList();

        List<String> recent = mine.stream()
            .sorted(Comparator.comparing(Solve::solvedAt).reversed())
            .limit(5)
            .map(s -> java.util.Objects.requireNonNull(byId.get(s.problemId())).title())
            .toList();

        return new Report(solvedIds.size(), catalog.size(), score, byDifficulty, topics, weakest,
            streaks(mine, today, zone), recent, next);
    }

    static Streaks streaks(List<Solve> solves, LocalDate today) {
        return streaks(solves, today, ZoneOffset.UTC);
    }

    /**
     * Days are calendar days in {@code zone}. The current streak survives until the end of the day after the last
     * solve.
     */
    public static Streaks streaks(List<Solve> solves, LocalDate today, ZoneId zone) {
        TreeSet<LocalDate> days = new TreeSet<>();
        solves.forEach(s -> days.add(s.solvedAt().atZone(zone).toLocalDate()));
        int longest = 0;
        int run = 0;
        LocalDate prev = null;
        for (LocalDate d : days) {
            run = prev != null && prev.plusDays(1).equals(d) ? run + 1 : 1;
            longest = Math.max(longest, run);
            prev = d;
        }
        int current = 0;
        LocalDate cursor = days.contains(today) ? today : today.minusDays(1);
        while (days.contains(cursor)) {
            current++;
            cursor = cursor.minusDays(1);
        }
        int active = (int) days.stream().filter(d -> !d.isBefore(today.minusDays(29)) && !d.isAfter(today)).count();
        return new Streaks(current, longest, active);
    }
}
