package com.abhi.dsaledger.ai;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * BERT-style uncased WordPiece tokenizer driven by a Hugging Face tokenizer.json vocabulary.
 *
 * <ol>
 *   <li>Normalise: drop control characters, map whitespace to spaces, pad CJK ideographs with spaces,
 *       lowercase, strip accents (NFD then remove combining marks).</li>
 *   <li>Pre-tokenise: split on whitespace; every punctuation character becomes its own word.</li>
 *   <li>WordPiece: greedy longest-match-first against the vocabulary, continuation pieces prefixed
 *       with "##"; a word that cannot be fully covered becomes [UNK].</li>
 * </ol>
 * Written here rather than pulled in as a native library so the whole embedding path is plain Java plus
 * ONNX Runtime, and so it can be unit tested token by token.
 */
public final class WordPieceTokenizer {

    public record Encoding(long[] inputIds, long[] attentionMask) {
    }

    private static final int MAX_CHARS_PER_WORD = 100;

    private final Map<String, Integer> vocab;
    private final int cls;
    private final int sep;
    private final int unk;
    private final int maxLength;

    WordPieceTokenizer(Map<String, Integer> vocab, int maxLength) {
        this.vocab = vocab;
        this.cls = required("[CLS]");
        this.sep = required("[SEP]");
        this.unk = required("[UNK]");
        this.maxLength = maxLength;
    }

    public static WordPieceTokenizer fromTokenizerJson(Path file, int maxLength) throws IOException {
        JsonNode model = new ObjectMapper().readTree(Files.readString(file)).path("model");
        if (!"WordPiece".equals(model.path("type").asText())) {
            throw new IllegalArgumentException("expected a WordPiece tokenizer.json, got " + model.path("type"));
        }
        Map<String, Integer> vocab = new HashMap<>();
        Iterator<Map.Entry<String, JsonNode>> it = model.path("vocab").fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            vocab.put(e.getKey(), e.getValue().asInt());
        }
        return new WordPieceTokenizer(vocab, maxLength);
    }

    private int required(String token) {
        Integer id = vocab.get(token);
        if (id == null) {
            throw new IllegalArgumentException("vocabulary has no " + token);
        }
        return id;
    }

    /** [CLS] tokens... [SEP], truncated to maxLength. */
    public Encoding encode(String text) {
        List<Integer> ids = new ArrayList<>();
        ids.add(cls);
        outer:
        for (String word : preTokenize(normalize(text))) {
            for (int id : wordPiece(word)) {
                if (ids.size() == maxLength - 1) {
                    break outer;
                }
                ids.add(id);
            }
        }
        ids.add(sep);
        long[] inputIds = new long[ids.size()];
        long[] mask = new long[ids.size()];
        for (int i = 0; i < inputIds.length; i++) {
            inputIds[i] = ids.get(i);
            mask[i] = 1;
        }
        return new Encoding(inputIds, mask);
    }

    /** A sentence pair, as a cross-encoder reads it: segment 0 is the first text, segment 1 the second. */
    public record PairEncoding(long[] inputIds, long[] attentionMask, long[] tokenTypeIds) {
    }

    /**
     * [CLS] a [SEP] b [SEP], cut to maxLength by trimming the longer text first (Hugging Face's
     * "longest_first"), so a long passage gives way before a short question does.
     */
    public PairEncoding encodePair(String a, String b) {
        List<Integer> first = pieces(a);
        List<Integer> second = pieces(b);
        while (first.size() + second.size() > maxLength - 3 && !(first.isEmpty() && second.isEmpty())) {
            List<Integer> longer = first.size() > second.size() ? first : second;
            longer.remove(longer.size() - 1);
        }
        int n = first.size() + second.size() + 3;
        long[] ids = new long[n];
        long[] mask = new long[n];
        long[] types = new long[n];
        int i = 0;
        ids[i++] = cls;
        for (int id : first) {
            ids[i++] = id;
        }
        ids[i++] = sep;
        int secondStart = i;
        for (int id : second) {
            ids[i++] = id;
        }
        ids[i] = sep;
        for (int t = 0; t < n; t++) {
            mask[t] = 1;
            types[t] = t >= secondStart ? 1 : 0;
        }
        return new PairEncoding(ids, mask, types);
    }

    private List<Integer> pieces(String text) {
        List<Integer> out = new ArrayList<>();
        for (String word : preTokenize(normalize(text))) {
            out.addAll(wordPiece(word));
        }
        return out;
    }

    /** Token strings (no [CLS]/[SEP]), for tests and debugging. */
    List<String> tokenize(String text) {
        Map<Integer, String> reverse = new HashMap<>();
        vocab.forEach((k, v) -> reverse.put(v, k));
        List<String> out = new ArrayList<>();
        for (String word : preTokenize(normalize(text))) {
            for (int id : wordPiece(word)) {
                out.add(reverse.get(id));
            }
        }
        return out;
    }

    static String normalize(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0 || cp == 0xFFFD || isControl(cp)) {
                continue;
            }
            if (isWhitespace(cp)) {
                sb.append(' ');
            } else if (isCjk(cp)) {
                sb.append(' ').appendCodePoint(cp).append(' ');
            } else {
                sb.appendCodePoint(cp);
            }
        }
        String lower = sb.toString().toLowerCase(java.util.Locale.ROOT);
        String nfd = Normalizer.normalize(lower, Normalizer.Form.NFD);
        StringBuilder out = new StringBuilder(nfd.length());
        for (int i = 0; i < nfd.length(); ) {
            int cp = nfd.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.getType(cp) != Character.NON_SPACING_MARK) {
                out.appendCodePoint(cp);
            }
        }
        return out.toString();
    }

    static List<String> preTokenize(String text) {
        List<String> words = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == ' ') {
                flush(words, current);
            } else if (isPunctuation(cp)) {
                flush(words, current);
                words.add(new String(Character.toChars(cp)));
            } else {
                current.appendCodePoint(cp);
            }
        }
        flush(words, current);
        return words;
    }

    private static void flush(List<String> words, StringBuilder current) {
        if (!current.isEmpty()) {
            words.add(current.toString());
            current.setLength(0);
        }
    }

    List<Integer> wordPiece(String word) {
        if (word.codePointCount(0, word.length()) > MAX_CHARS_PER_WORD) {
            return List.of(unk);
        }
        List<Integer> pieces = new ArrayList<>();
        int start = 0;
        while (start < word.length()) {
            int end = word.length();
            Integer found = null;
            while (start < end) {
                String sub = (start > 0 ? "##" : "") + word.substring(start, end);
                found = vocab.get(sub);
                if (found != null) {
                    break;
                }
                end = word.offsetByCodePoints(end, -1);
            }
            if (found == null) {
                return List.of(unk);
            }
            pieces.add(found);
            start = end;
        }
        return pieces;
    }

    private static boolean isWhitespace(int cp) {
        return cp == ' ' || cp == '\t' || cp == '\n' || cp == '\r' || Character.getType(cp) == Character.SPACE_SEPARATOR;
    }

    private static boolean isControl(int cp) {
        if (cp == '\t' || cp == '\n' || cp == '\r') {
            return false;
        }
        int t = Character.getType(cp);
        return t == Character.CONTROL || t == Character.FORMAT;
    }

    static boolean isPunctuation(int cp) {
        // ASCII symbols count as punctuation for BERT even where Unicode calls them symbols ($, +, ^, ...).
        if ((cp >= 33 && cp <= 47) || (cp >= 58 && cp <= 64) || (cp >= 91 && cp <= 96) || (cp >= 123 && cp <= 126)) {
            return true;
        }
        int t = Character.getType(cp);
        return t == Character.CONNECTOR_PUNCTUATION || t == Character.DASH_PUNCTUATION
            || t == Character.START_PUNCTUATION || t == Character.END_PUNCTUATION
            || t == Character.INITIAL_QUOTE_PUNCTUATION || t == Character.FINAL_QUOTE_PUNCTUATION
            || t == Character.OTHER_PUNCTUATION;
    }

    private static boolean isCjk(int cp) {
        return (cp >= 0x4E00 && cp <= 0x9FFF) || (cp >= 0x3400 && cp <= 0x4DBF) || (cp >= 0x20000 && cp <= 0x2A6DF)
            || (cp >= 0x2A700 && cp <= 0x2B73F) || (cp >= 0x2B740 && cp <= 0x2B81F) || (cp >= 0x2B820 && cp <= 0x2CEAF)
            || (cp >= 0xF900 && cp <= 0xFAFF) || (cp >= 0x2F800 && cp <= 0x2FA1F);
    }
}
