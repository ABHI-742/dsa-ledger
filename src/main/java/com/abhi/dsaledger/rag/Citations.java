package com.abhi.dsaledger.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Checks the [S#] citations in an answer against the passages it was given. A model can cite a passage number
 * that does not exist ([S7] with four passages), or answer without citing anything; either means the reader
 * cannot check the claim.
 *
 * @param cited   the passage numbers cited that exist, in ascending order
 * @param unknown cited numbers with no such passage
 * @param outcome ok (cites, and every citation exists), unknown_source (at least one does not), or none (no
 *                citation at all)
 */
public record Citations(List<Integer> cited, List<Integer> unknown, String outcome) {

    /** A bracket with one or more passage references: [S1], [S1, S3], [S1][S2] or [S1, 3]. */
    private static final Pattern BRACKET = Pattern.compile("\\[\\s*S\\d+(?:\\s*[,;]\\s*S?\\d+)*\\s*]");
    private static final Pattern NUMBER = Pattern.compile("\\d+");

    public static Citations check(String answer, List<LectureService.Source> sources) {
        Set<Integer> known = sources.stream().map(LectureService.Source::n).collect(Collectors.toSet());
        Set<Integer> cited = new TreeSet<>();
        Set<Integer> unknown = new TreeSet<>();
        Matcher m = BRACKET.matcher(answer == null ? "" : answer);
        while (m.find()) {
            Matcher n = NUMBER.matcher(m.group());
            while (n.find()) {
                int number = Integer.parseInt(n.group());
                (known.contains(number) ? cited : unknown).add(number);
            }
        }
        String outcome = !unknown.isEmpty() ? "unknown_source" : cited.isEmpty() ? "none" : "ok";
        return new Citations(new ArrayList<>(cited), new ArrayList<>(unknown), outcome);
    }

    /** The answer with its citation brackets removed, for checking the claims themselves. */
    static String strip(String answer) {
        return BRACKET.matcher(answer).replaceAll("");
    }
}
