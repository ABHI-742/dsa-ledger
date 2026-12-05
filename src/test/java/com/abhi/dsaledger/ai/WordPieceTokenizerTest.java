package com.abhi.dsaledger.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

class WordPieceTokenizerTest {

    private static final Map<String, Integer> VOCAB = Map.ofEntries(
        Map.entry("[PAD]", 0), Map.entry("[UNK]", 1), Map.entry("[CLS]", 2), Map.entry("[SEP]", 3),
        Map.entry("un", 4), Map.entry("##aff", 5), Map.entry("##able", 6), Map.entry("graph", 7),
        Map.entry("##s", 8), Map.entry(",", 9), Map.entry("cafe", 10), Map.entry("o", 11), Map.entry("(", 12),
        Map.entry(")", 13), Map.entry("log", 14), Map.entry("n", 15));

    private final WordPieceTokenizer tiny = new WordPieceTokenizer(VOCAB, 8);

    @Test
    void greedyLongestMatchWithContinuationPieces() {
        assertThat(tiny.tokenize("unaffable")).containsExactly("un", "##aff", "##able");
        assertThat(tiny.tokenize("Graphs")).containsExactly("graph", "##s");
    }

    @Test
    void punctuationSplitsAndUnknownWordsBecomeUnk() {
        assertThat(tiny.tokenize("graph,zebra O(log n)"))
            .containsExactly("graph", ",", "[UNK]", "o", "(", "log", "n", ")");
    }

    @Test
    void lowercasesAndStripsAccents() {
        assertThat(tiny.tokenize("CAFÉ")).containsExactly("cafe");
        assertThat(WordPieceTokenizer.normalize("Ünïcode\tTab\u0007")).isEqualTo("unicode tab");
    }

    @Test
    void encodeAddsClsSepAndTruncates() {
        WordPieceTokenizer.Encoding e = tiny.encode("graphs graphs graphs graphs");
        // [CLS] + 6 pieces (truncated from 8) + [SEP] = maxLength 8
        assertThat(e.inputIds()).containsExactly(2, 7, 8, 7, 8, 7, 8, 3);
        assertThat(e.attentionMask()).containsOnly(1);
    }

    @Test
    void matchesBertUncasedIdsWithTheRealVocabulary() throws Exception {
        WordPieceTokenizer real = WordPieceTokenizer.fromTokenizerJson(
            ModelFiles.requireOrSkip().resolve("tokenizer.json"), 256);
        // Reference ids from the bert-base-uncased vocabulary that MiniLM shares.
        assertThat(real.encode("Hello world!").inputIds()).containsExactly(101, 7592, 2088, 999, 102);
        assertThat(real.tokenize("tokenization")).containsExactly("token", "##ization");
    }
}
