package com.abhi.dsaledger.rag;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.abhi.dsaledger.ai.EmbeddingClient;

/**
 * How much of a generated answer the retrieved passages support: a cheap, local stand-in for a faithfulness
 * judge. Each claim (sentence) of the answer is compared with every passage sentence, and with every pair of
 * neighbouring sentences, since one claim often draws on two. A claim is supported when its best match is close
 * in meaning (embedding similarity) and its content words, names and numbers included, appear in the passages
 * (lexical coverage). The score is the share of supported claims.
 *
 * <p>What it catches: claims the passages say nothing about, such as an invented name, date or step. What it
 * does not: a claim that uses the passage's own words to say the opposite ("linear" for "logarithmic"), which
 * needs an entailment model. AnswerFaithfulnessEvalTest measures both.
 */
public class Groundedness {

    /**
     * @param score       supported claims / all claims, or null when the answer makes no checkable claim
     * @param claims      how many sentences were checked
     * @param unsupported the claims that were not supported, as written
     */
    public record Result(@Nullable Double score, int claims, List<String> unsupported) {
        public static final Result NONE = new Result(null, 0, List.of());
    }

    /** One claim's evidence, kept for the evaluation. */
    public record ClaimSupport(String claim, double similarity, double coverage) {
    }

    private static final Set<String> STOPWORDS = Set.of(
        "the", "and", "for", "that", "this", "with", "you", "your", "are", "was", "were", "can", "not", "but", "its",
        "into", "from", "then", "than", "when", "which", "what", "how", "why", "has", "have", "had", "will", "would",
        "should", "could", "each", "every", "one", "all", "any", "also", "only", "just", "more", "most", "very",
        "use", "uses", "used", "using", "does", "did", "there", "their", "them", "they", "these", "those", "about",
        "over", "out", "our", "may", "lecture", "lectures", "passage", "passages", "excerpt", "excerpts");

    private final EmbeddingClient embeddings;
    private final double minSimilarity;
    private final double minCoverage;

    public Groundedness(EmbeddingClient embeddings, double minSimilarity, double minCoverage) {
        this.embeddings = embeddings;
        this.minSimilarity = minSimilarity;
        this.minCoverage = minCoverage;
    }

    public Result score(String answer, List<String> passages) {
        List<ClaimSupport> support = support(answer, passages);
        if (support.isEmpty()) {
            return Result.NONE;
        }
        List<String> unsupported = support.stream().filter(c -> !supported(c)).map(ClaimSupport::claim).toList();
        double score = 1 - (double) unsupported.size() / support.size();
        return new Result(Math.round(score * 1000) / 1000.0, support.size(), unsupported);
    }

    public boolean supported(ClaimSupport c) {
        return c.similarity() >= minSimilarity && c.coverage() >= minCoverage;
    }

    public List<ClaimSupport> support(String answer, List<String> passages) {
        List<String> claims = claims(answer);
        List<String> units = units(passages);
        if (claims.isEmpty() || units.isEmpty()) {
            return List.of();
        }
        List<String> all = new ArrayList<>(claims);
        all.addAll(units);
        List<float[]> vectors = embeddings.embed(all);
        Set<String> passageWords = new HashSet<>();
        passages.forEach(p -> passageWords.addAll(contentWords(p)));
        List<ClaimSupport> out = new ArrayList<>(claims.size());
        for (int i = 0; i < claims.size(); i++) {
            double best = 0;
            for (int u = 0; u < units.size(); u++) {
                best = Math.max(best, cosine(vectors.get(i), vectors.get(claims.size() + u)));
            }
            Set<String> words = contentWords(claims.get(i));
            long covered = words.stream().filter(passageWords::contains).count();
            out.add(new ClaimSupport(claims.get(i), best, words.isEmpty() ? 1 : (double) covered / words.size()));
        }
        return out;
    }

    /** Answer sentences that state something: citation brackets removed, very short fragments skipped. */
    static List<String> claims(String answer) {
        List<String> out = new ArrayList<>();
        for (String s : sentences(Citations.strip(answer == null ? "" : answer))) {
            if (contentWords(s).size() >= 3) {
                out.add(s);
            }
        }
        return out;
    }

    /** Every passage sentence, and every pair of neighbouring sentences. */
    static List<String> units(List<String> passages) {
        List<String> out = new ArrayList<>();
        for (String p : passages) {
            List<String> s = sentences(p);
            for (int i = 0; i < s.size(); i++) {
                out.add(s.get(i));
                if (i + 1 < s.size()) {
                    out.add(s.get(i) + " " + s.get(i + 1));
                }
            }
        }
        return out;
    }

    static List<String> sentences(String text) {
        List<String> out = new ArrayList<>();
        for (String s : text.split("(?<=[.?!])\\s+|\\n+")) {
            String t = s.strip();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    /** Lowercased words of three or more letters, or any number, without stopwords; a plural "s" is dropped. */
    public static Set<String> contentWords(String text) {
        Set<String> out = new HashSet<>();
        for (String t : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            boolean number = !t.isEmpty() && t.chars().allMatch(Character::isDigit);
            if ((t.length() >= 3 || number) && !STOPWORDS.contains(t)) {
                out.add(t.length() > 3 && t.endsWith("s") && !t.endsWith("ss") ? t.substring(0, t.length() - 1) : t);
            }
        }
        return out;
    }

    private static double cosine(float[] a, float[] b) {
        double dot = 0;
        double na = 0;
        double nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return na == 0 || nb == 0 ? 0 : dot / Math.sqrt(na * nb);
    }
}
