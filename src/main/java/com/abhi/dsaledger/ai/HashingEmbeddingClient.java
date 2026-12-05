package com.abhi.dsaledger.ai;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Offline embedder: hashes word unigrams and bigrams into a fixed-size signed vector, weights them by
 * 1 + log(term frequency) and L2-normalises. Cosine similarity between two vectors then tracks lexical
 * overlap. It does not know synonyms ("BFS" and "breadth-first" do not match), which is the trade for
 * needing no model, no download and no API key.
 */
public class HashingEmbeddingClient implements EmbeddingClient {

    private static final Set<String> STOP = Set.of(
        "a", "an", "and", "are", "as", "at", "be", "by", "for", "from", "how", "i", "in", "is", "it", "of",
        "on", "or", "so", "that", "the", "this", "to", "we", "what", "when", "which", "with", "you", "your",
        "do", "does", "can", "if", "then", "there", "they", "these", "those", "was", "will", "our", "us");

    private final int dimensions;

    public HashingEmbeddingClient(int dimensions) {
        this.dimensions = dimensions;
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        List<float[]> out = new ArrayList<>(texts.size());
        for (String t : texts) {
            out.add(embedOne(t));
        }
        return out;
    }

    float[] embedOne(String text) {
        List<String> tokens = tokens(text);
        Map<String, Integer> tf = new HashMap<>();
        for (int i = 0; i < tokens.size(); i++) {
            tf.merge(tokens.get(i), 1, Integer::sum);
            if (i + 1 < tokens.size()) {
                tf.merge(tokens.get(i) + "_" + tokens.get(i + 1), 1, Integer::sum);
            }
        }
        float[] v = new float[dimensions];
        tf.forEach((feature, count) -> {
            int h = fnv1a(feature);
            int index = Math.floorMod(h, dimensions);
            float sign = (h >>> 31) == 0 ? 1f : -1f;
            // Bigrams count a little less than single words.
            float weight = (float) (1 + Math.log(count)) * (feature.indexOf('_') >= 0 ? 0.5f : 1f);
            v[index] += sign * weight;
        });
        double norm = 0;
        for (float x : v) {
            norm += x * x;
        }
        if (norm > 0) {
            float inv = (float) (1 / Math.sqrt(norm));
            for (int i = 0; i < v.length; i++) {
                v[i] *= inv;
            }
        }
        return v;
    }

    public static List<String> tokens(String text) {
        List<String> out = new ArrayList<>();
        for (String raw : text.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (raw.isEmpty() || STOP.contains(raw)) {
                continue;
            }
            out.add(stem(raw));
        }
        return out;
    }

    /** Just enough folding that "arrays"/"array" and "sorted"/"sort" meet. */
    static String stem(String w) {
        if (w.length() > 5 && w.endsWith("ing")) {
            return w.substring(0, w.length() - 3);
        }
        if (w.length() > 4 && w.endsWith("ed")) {
            return w.substring(0, w.length() - 2);
        }
        if (w.length() > 3 && w.endsWith("s") && !w.endsWith("ss")) {
            return w.substring(0, w.length() - 1);
        }
        return w;
    }

    private static int fnv1a(String s) {
        int h = 0x811C9DC5;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= b;
            h *= 0x01000193;
        }
        return h;
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    @Override
    public String name() {
        return "hashing";
    }
}
