package com.abhi.dsaledger.rag;

import java.util.ArrayList;
import java.util.List;

import com.abhi.dsaledger.rag.TranscriptParser.Cue;

/**
 * Groups cues into chunks of roughly {@code targetChars}, preferring to end a chunk where a cue ends a
 * sentence. Each chunk repeats up to {@code overlapChars} of trailing cues from the previous one, so a
 * thought split across a boundary still appears whole in one chunk. A chunk starts at its first cue's time.
 */
public final class TranscriptChunker {

    public record Chunk(int index, int startSeconds, String text) {
    }

    private final int targetChars;
    private final int overlapChars;

    public TranscriptChunker(int targetChars, int overlapChars) {
        if (targetChars < 100 || overlapChars < 0 || overlapChars >= targetChars) {
            throw new IllegalArgumentException("need targetChars >= 100 and 0 <= overlapChars < targetChars");
        }
        this.targetChars = targetChars;
        this.overlapChars = overlapChars;
    }

    public List<Chunk> chunk(List<Cue> cues) {
        List<Chunk> chunks = new ArrayList<>();
        List<Cue> current = new ArrayList<>();
        int length = 0;
        int newCues = 0; // cues added since the overlap carried in; a chunk of only overlap is not emitted
        for (Cue cue : cues) {
            current.add(cue);
            length += cue.text().length() + 1;
            newCues++;
            boolean sentenceEnd = cue.text().matches(".*[.?!][\"')\\]]?$");
            if (length >= targetChars || (sentenceEnd && length >= targetChars * 0.6)) {
                chunks.add(toChunk(chunks.size(), current));
                current = overlapTail(current);
                length = current.stream().mapToInt(c -> c.text().length() + 1).sum();
                newCues = 0;
            }
        }
        if (newCues > 0) {
            chunks.add(toChunk(chunks.size(), current));
        }
        return chunks;
    }

    private List<Cue> overlapTail(List<Cue> cues) {
        List<Cue> tail = new ArrayList<>();
        int length = 0;
        for (int i = cues.size() - 1; i > 0; i--) { // never carry the whole chunk
            int add = cues.get(i).text().length() + 1;
            if (length + add > overlapChars) {
                break;
            }
            tail.add(0, cues.get(i));
            length += add;
        }
        return tail;
    }

    private static Chunk toChunk(int index, List<Cue> cues) {
        StringBuilder sb = new StringBuilder();
        for (Cue c : cues) {
            sb.append(sb.isEmpty() ? "" : " ").append(c.text());
        }
        return new Chunk(index, cues.get(0).startSeconds(), sb.toString());
    }
}
