package com.abhi.dsaledger.rag;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import com.abhi.dsaledger.ai.EmbeddingClient;
import com.abhi.dsaledger.ai.LlmClient;
import com.abhi.dsaledger.config.DsaLedgerProperties;
import com.abhi.dsaledger.rag.ChunkStore.Hit;
import com.abhi.dsaledger.rag.TranscriptChunker.Chunk;
import com.abhi.dsaledger.web.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lecture Q&amp;A: transcripts are parsed into timed cues, chunked, embedded and stored in pgvector.
 * A question is embedded the same way, the nearest chunks are retrieved, and either the configured LLM
 * answers from them with [S#] citations, or (no LLM) the best-matching sentences are returned verbatim.
 */
@Service
public class LectureService {

    public record Source(int n, long lectureId, String title, int startSeconds, String timestamp, String link,
                         double score, String excerpt) {
    }

    public record Answer(String answer, String mode, String provider, List<Source> sources) {
    }

    public record Ingested(long lectureId, int cues, int chunks, String embedding) {
    }

    static final int COLUMN_DIMENSIONS = 384;
    private static final int EMBED_BATCH = 64;
    private static final String SYSTEM_PROMPT = """
        You answer questions about data-structures-and-algorithms lectures.
        Use only the numbered transcript excerpts you are given. Cite them inline as [S1], [S2].
        If the excerpts do not contain the answer, say that the lectures do not cover it. Be concise.""";

    private static final Logger log = LoggerFactory.getLogger(LectureService.class);

    private final LectureRepository lectures;
    private final ChunkStore chunks;
    private final EmbeddingClient embeddings;
    private final LlmClient llm;
    private final TranscriptChunker chunker;
    private final MeterRegistry meters;
    private final int defaultTopK;
    private final TransactionTemplate tx;

    public LectureService(LectureRepository lectures, ChunkStore chunks, EmbeddingClient embeddings, LlmClient llm,
                          DsaLedgerProperties props, MeterRegistry meters, TransactionTemplate tx) {
        if (embeddings.dimensions() != COLUMN_DIMENSIONS) {
            throw new IllegalStateException("embedding dimensions must be " + COLUMN_DIMENSIONS
                + " to match lecture_chunk.embedding, got " + embeddings.dimensions());
        }
        this.lectures = lectures;
        this.chunks = chunks;
        this.embeddings = embeddings;
        this.llm = llm;
        this.chunker = new TranscriptChunker(props.rag().chunkTargetChars(), props.rag().chunkOverlapChars());
        this.meters = meters;
        this.defaultTopK = props.rag().topK();
        this.tx = tx;
    }

    /** Embeds first (possibly a remote call), then writes the lecture and its chunks in one short transaction. */
    public Ingested ingest(String title, String videoUrl, Set<String> topics, String transcript) {
        List<TranscriptParser.Cue> cues = TranscriptParser.parse(transcript);
        if (cues.isEmpty()) {
            throw ApiException.badRequest("transcript has no text");
        }
        List<Chunk> parts = chunker.chunk(cues);
        List<float[]> vectors = new ArrayList<>(parts.size());
        for (int i = 0; i < parts.size(); i += EMBED_BATCH) {
            List<String> batch = parts.subList(i, Math.min(parts.size(), i + EMBED_BATCH)).stream()
                .map(Chunk::text).toList();
            vectors.addAll(embeddings.embed(batch));
        }
        Lecture lecture = tx.execute(status -> {
            Lecture saved = lectures.save(new Lecture(title, videoUrl, topics));
            chunks.insertAll(saved.getId(), parts, vectors);
            return saved;
        });
        meters.counter("dsaledger.rag.chunks_ingested").increment(parts.size());
        log.info("Ingested lecture {} '{}': {} cues, {} chunks", lecture.getId(), title, cues.size(), parts.size());
        return new Ingested(lecture.getId(), cues.size(), parts.size(), embeddings.name());
    }

    public Answer ask(String question, Long lectureId, Integer topK) {
        if (lectureId != null && !lectures.existsById(lectureId)) {
            throw ApiException.notFound("lecture");
        }
        int k = topK == null ? defaultTopK : topK;
        Timer.Sample sample = Timer.start(meters);
        float[] q = embeddings.embed(List.of(question)).get(0);
        if (isZero(q)) {
            throw ApiException.badRequest("question has no searchable words");
        }
        List<Hit> hits = chunks.search(q, k, lectureId);
        List<Source> sources = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            Hit h = hits.get(i);
            sources.add(new Source(i + 1, h.lectureId(), h.title(), h.startSeconds(),
                TranscriptParser.formatTimestamp(h.startSeconds()), link(h.videoUrl(), h.startSeconds()),
                Math.round(h.score() * 1000) / 1000.0, h.content()));
        }

        Answer answer;
        if (hits.isEmpty()) {
            answer = new Answer("No lecture transcripts have been added yet.", "empty", llm.name(), List.of());
        } else if (llm.enabled()) {
            answer = new Answer(llm.complete(SYSTEM_PROMPT, prompt(question, sources)), "generated", llm.name(),
                sources);
        } else {
            answer = new Answer(extractive(question, sources), "extractive", llm.name(), sources);
        }
        sample.stop(meters.timer("dsaledger.rag.ask", "mode", answer.mode()));
        return answer;
    }

    static String prompt(String question, List<Source> sources) {
        String context = sources.stream()
            .map(s -> "[S%d | %s | %s]\n%s".formatted(s.n(), s.title(), s.timestamp(), s.excerpt()))
            .collect(Collectors.joining("\n\n"));
        return "Transcript excerpts:\n\n" + context + "\n\nQuestion: " + question;
    }

    /**
     * Without an LLM: pick the (up to) three sentences across the retrieved chunks that share the most
     * words with the question, keep them in source order, and cite where each came from.
     */
    static String extractive(String question, List<Source> sources) {
        Set<String> qWords = words(question);
        record Scored(int source, int order, String sentence, double score) {
        }
        List<Scored> scored = new ArrayList<>();
        int order = 0;
        for (Source s : sources) {
            for (String sentence : s.excerpt().split("(?<=[.?!])\\s+")) {
                Set<String> w = words(sentence);
                if (w.isEmpty()) {
                    continue;
                }
                long overlap = w.stream().filter(qWords::contains).count();
                // Light preference for the higher-ranked source when overlap ties.
                scored.add(new Scored(s.n(), order++, sentence.trim(), overlap + s.score() * 0.1));
            }
        }
        // Overlapping chunks repeat sentences; keep each sentence once.
        Set<String> seen = new HashSet<>();
        List<Scored> best = scored.stream()
            .sorted(Comparator.comparingDouble(Scored::score).reversed())
            .filter(s -> seen.add(s.sentence()))
            .limit(3)
            .sorted(Comparator.comparingInt(Scored::order))
            .toList();
        String body = best.stream().map(b -> b.sentence() + " [S" + b.source() + "]")
            .collect(Collectors.joining(" "));
        return "No language model is configured, so this answer is quoted from the closest transcript passages: "
            + body;
    }

    private static Set<String> words(String text) {
        Set<String> out = new HashSet<>();
        for (String t : text.toLowerCase(java.util.Locale.ROOT).split("[^a-z0-9]+")) {
            if (t.length() > 2) {
                out.add(t);
            }
        }
        return out;
    }

    static String link(String videoUrl, int seconds) {
        if (videoUrl == null || videoUrl.isBlank()) {
            return null;
        }
        if (videoUrl.contains("youtube.com/watch") || videoUrl.contains("youtu.be/")) {
            return videoUrl + (videoUrl.contains("?") ? "&" : "?") + "t=" + seconds + "s";
        }
        return videoUrl + "#t=" + seconds;
    }

    private static boolean isZero(float[] v) {
        for (float x : v) {
            if (x != 0f) {
                return false;
            }
        }
        return true;
    }
}
