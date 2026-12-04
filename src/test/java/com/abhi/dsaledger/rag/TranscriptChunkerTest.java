package com.abhi.dsaledger.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import com.abhi.dsaledger.rag.TranscriptChunker.Chunk;
import com.abhi.dsaledger.rag.TranscriptParser.Cue;
import org.junit.jupiter.api.Test;

class TranscriptChunkerTest {

    /** 30 cues of ~50 chars, one every 10 s, each ending a sentence. */
    private static List<Cue> cues() {
        List<Cue> cues = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            cues.add(new Cue(i * 10, "Sentence number %02d talks about a tree or graph.".formatted(i)));
        }
        return cues;
    }

    @Test
    void chunksStayNearTheTargetAndStartAtTheirFirstCue() {
        List<Chunk> chunks = new TranscriptChunker(200, 60).chunk(cues());
        assertThat(chunks).hasSizeGreaterThan(5);
        for (int i = 0; i < chunks.size(); i++) {
            Chunk c = chunks.get(i);
            assertThat(c.index()).isEqualTo(i);
            assertThat(c.text().length()).isLessThanOrEqualTo(260);
            int firstCue = Integer.parseInt(c.text().substring(16, 18));
            assertThat(c.startSeconds()).isEqualTo(firstCue * 10);
        }
    }

    @Test
    void consecutiveChunksOverlapAndEveryCueIsCovered() {
        List<Chunk> chunks = new TranscriptChunker(200, 60).chunk(cues());
        for (int i = 1; i < chunks.size(); i++) {
            String prev = chunks.get(i - 1).text();
            String firstSentenceOfNext = chunks.get(i).text().split("(?<=\\.) ")[0];
            assertThat(prev).contains(firstSentenceOfNext);
        }
        String all = String.join(" ", chunks.stream().map(Chunk::text).toList());
        for (Cue c : cues()) {
            assertThat(all).contains(c.text());
        }
    }

    @Test
    void lastChunkIsNotJustRepeatedOverlap() {
        List<Chunk> chunks = new TranscriptChunker(200, 60).chunk(cues());
        assertThat(chunks.get(chunks.size() - 1).text()).contains("number 29");
        assertThat(chunks.get(chunks.size() - 2).text()).doesNotContain("number 29");
    }

    @Test
    void oneShortCueGivesOneChunk() {
        assertThat(new TranscriptChunker(600, 120).chunk(List.of(new Cue(7, "Only this."))))
            .containsExactly(new Chunk(0, 7, "Only this."));
    }

    @Test
    void rejectsOverlapNotSmallerThanTarget() {
        assertThatThrownBy(() -> new TranscriptChunker(200, 200)).isInstanceOf(IllegalArgumentException.class);
    }
}
